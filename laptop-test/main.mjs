// Test program for the laptop, in the same Electron version as Only Whispers.
// It answers every dictation with "hello test" and never saves the sound.
//
// Start: pnpm start --data <folder outside the repo> [--minutes 60] [--name <name>] [--pair] [--only-relay] [--relay <address>]
//   [--wait <seconds before the answer>] [--error <error code to answer>] [--find-port <port for the search, not 42159>]
// Give --name before --relay. Electron does not start when --name comes after a web address.
// --pair shows a QR code for a new phone. It also writes it to pairing-link.txt.
// It is also open for "Pairing nearby" then. The 6 digits are in the window and in near-digits.txt. A test script can
// answer with "match" or "no" in near-answer.txt, but only after it compared the digits with the ones on the phone.
// The folder holds: key.bin (encrypted by Windows), phones.json (the paired phones) and log.txt (times, sizes and path only).
import { app, BrowserWindow, safeStorage } from 'electron'
import { SecretKey } from '@number0/iroh'
import { appendFileSync, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { hostname } from 'node:os'
import { join, resolve } from 'node:path'
import QRCode from 'qrcode'
import { FIND_PORT, startReceiver } from './receiver.mjs'

const option = (name) => {
  const at = process.argv.indexOf(name)
  return at < 0 ? undefined : process.argv[at + 1]
}
if (!option('--data')) throw new Error('Give a folder with --data.')
const folder = resolve(option('--data'))
mkdirSync(folder, { recursive: true })
app.setPath('userData', join(folder, 'electron'))

function log(entry) {
  const line = JSON.stringify({ time: new Date().toISOString(), ...entry })
  console.log(line)
  appendFileSync(join(folder, 'log.txt'), line + '\n')
}

function secretKey() {
  const file = join(folder, 'key.bin')
  if (!existsSync(file))
    writeFileSync(file, safeStorage.encryptString(Buffer.from(SecretKey.generate().toBytes()).toString('hex')))
  return Buffer.from(safeStorage.decryptString(readFileSync(file)), 'hex')
}

let texts = 0

// Read again for each dictation, so you can remove a phone from the file without a restart.
const phonesFile = join(folder, 'phones.json')
const phones = () => (existsSync(phonesFile) ? JSON.parse(readFileSync(phonesFile, 'utf8')) : [])

function addPhone(id, name) {
  const old = phones().filter((phone) => phone.id === id)
  const save = (entries) => writeFileSync(phonesFile, JSON.stringify([...phones().filter((phone) => phone.id !== id), ...entries], null, 2))
  save([{ id, name, paired: new Date().toISOString() }])
  return () => save(old)
}

const digitsFile = join(folder, 'near-digits.txt')
const answerFile = join(folder, 'near-answer.txt')
let pairWindow = null
// Runs a function of the page. The page is gone when the user closed the window.
const inPage = (code) => pairWindow?.webContents.executeJavaScript(code).catch(() => false)

async function isSame(digits, signal) {
  const text = digits.slice(0, 3) + ' ' + digits.slice(3)
  rmSync(answerFile, { force: true })
  writeFileSync(digitsFile, digits)
  signal.addEventListener('abort', () => {
    rmSync(digitsFile, { force: true })
    inPage('hide()')
  })
  const script = new Promise((done) => {
    const timer = setInterval(() => {
      if (existsSync(answerFile)) done(readFileSync(answerFile, 'utf8').trim() === 'match')
    }, 100)
    signal.addEventListener('abort', () => clearInterval(timer))
  })
  return Promise.race([script, inPage(`compare(${JSON.stringify(text)})`)])
}

const RESULTS = {
  paired: 'Paired with NAME',
  'not paired': 'Not paired. This computer saved nothing. Does your phone say "Paired"? Then remove this computer there. If not, try again, or use the QR code.',
  lost: 'Connection lost. This computer saved nothing. Try again, or use the QR code.',
  unsure: 'Connection lost at the last step. Does your phone say "Paired"? Then it works. If not, pair it again.',
}
// textContent, not HTML: the name comes from another device.
const showResult = (result, name) => inPage(`show(${JSON.stringify(RESULTS[result].replace('NAME', () => name))})`)

const page = (qrCode) => `<!doctype html><meta charset="utf-8"><title>Pair a phone</title>
<style>body{font:18px sans-serif;text-align:center}#digits{font:64px monospace}button{font-size:18px;padding:12px 24px;margin:8px}</style>
<img src="${qrCode}" width="420"><p id="text">Scan the QR code, or find this laptop on the phone.</p>
<div id="near" hidden><p>A phone wants to pair. Does your phone show the same numbers?</p><p id="digits"></p>
<button id="same">Codes match</button><button id="other">They don't match</button></div>
<script>
const $ = (id) => document.getElementById(id)
const hide = () => { $('near').hidden = true }
const show = (text) => { hide(); $('text').textContent = text }
// A click in the first second does not count: a stranger can take the place of the phone at the moment of the click.
const compare = (digits) => new Promise((done) => {
  const shown = performance.now()
  $('digits').textContent = digits
  $('near').hidden = false
  document.activeElement.blur()
  $('same').onclick = () => performance.now() - shown >= 1000 && done(true)
  $('other').onclick = () => done(false)
})
</script>`

// "refused" means that this laptop is not on the list of the relay.
async function relayState(endpoint) {
  if (!option('--relay')) return 'off'
  for (let i = 0; i < 20; i++) {
    const [status] = endpoint.homeRelayStatus()
    if (status?.isConnected) return 'connected'
    if (status?.authDeniedReason) return 'refused'
    await new Promise((done) => setTimeout(done, 500))
  }
  return 'no_connection'
}

app.whenReady().then(async () => {
  const laptop = await startReceiver({
    secretKey: secretKey(),
    name: option('--name') ?? hostname(),
    isPaired: (id) => phones().some((phone) => phone.id === id),
    addPhone,
    isSame,
    showResult,
    answer: async () => {
      await new Promise((done) => setTimeout(done, Number(option('--wait') ?? 0) * 1000))
      return option('--error') ? { error: option('--error') } : { text: 'hello test', language: 'en' }
    },
    // Only Whispers saves the text in its history here. This program only counts.
    keep: () => {
      log({ event: 'kept_in_history', texts: ++texts })
      return () => log({ event: 'deleted_from_history', texts: --texts })
    },
    log,
    relay: option('--relay'),
    findPort: Number(option('--find-port') ?? FIND_PORT),
    onlyRelay: process.argv.includes('--only-relay'),
  })
  // iroh needs a moment to list the addresses of this computer.
  await new Promise((done) => setTimeout(done, 1000))
  if (process.argv.includes('--pair')) {
    const link = laptop.pairingLink()
    writeFileSync(join(folder, 'pairing-link.txt'), link)
    const window = (pairWindow = new BrowserWindow({ width: 640, height: 700, alwaysOnTop: true, title: 'Pair a phone (5 minutes)' }))
    window.setMenu(null)
    // Without this the test program stops when the user closes the window.
    app.on('window-all-closed', () => {
      pairWindow = null
      laptop.stopPairing()
    })
    window.on('page-title-updated', (event) => event.preventDefault())
    await window.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(page(await QRCode.toDataURL(link, { width: 600 }))))
  }
  log({
    event: 'ready',
    electron: process.versions.electron,
    // Not the address: the user sends this file to others.
    relay: await relayState(laptop.endpoint),
    directAddresses: laptop.endpoint.addr().directAddresses().length,
  })
  setTimeout(async () => {
    // The phone sees at once that this program ends.
    await laptop.close()
    app.quit()
  }, Number(option('--minutes') ?? 60) * 60_000)
}).catch((error) => {
  console.error(error)
  app.exit(1)
})
