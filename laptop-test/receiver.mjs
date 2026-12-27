// Pairs phones and receives their dictations over iroh. The message contract is in ../CONTRACT.md.
import { Endpoint, EndpointAddr, EndpointTicket, RelayMap, RelayMode, presetMinimal } from '@number0/iroh'
import { createHash, randomBytes } from 'node:crypto'
import { createSocket } from 'node:dgram'
import { BlockList } from 'node:net'
import { networkInterfaces } from 'node:os'

export const ALPN = Buffer.from('only-whispers/dictation/1')
export const PAIR_ALPN = Buffer.from('only-whispers/pair/1')
export const NEAR_ALPN = Buffer.from('only-whispers/pair-near/1')
export const FIND_PORT = 42159
// The first free one. The firewall rule of the laptop names all of them.
export const PORTS = [42158, 42160, 42161, 42162, 42163, 42164, 42165, 42166, 42167]
const CODE_MS = 5 * 60_000
const PAIR_MS = 10_000
// Pairing nearby: a stranger has 5 chances in 1,000,000 for each QR code.
const MAX_TRIES = 5
const COMPARE_MS = 120_000
// iroh can need this long to see that a connection is lost.
const LOST_MS = 35_000
const MAX_NAME = 60
const MAX_HEADER = 4096
// 10 minutes of 16 kHz, 16-bit, mono sound.
const MAX_AUDIO = 10 * 60 * 32000

export async function startReceiver({
  secretKey,
  name,
  isPaired,
  // Saves a phone. Returns a function that takes back only this entry (an older one of this phone comes back). Both can be async.
  addPhone,
  // Pairing nearby: shows the 6 digits and returns what the user says, true or false. The signal says when they must go away.
  isSame = async () => false,
  // Shows how pairing nearby ended: "paired", "not paired", "lost" or "unsure". With the name of the phone when it is saved.
  showResult = () => {},
  answer,
  // Saves a text in the history of the laptop. Returns a function that deletes it again. Both can be async.
  keep,
  log,
  relay = null,
  onlyRelay = false,
  ports = PORTS,
  findPort = FIND_PORT,
  now = Date.now,
  compareMs = COMPARE_MS,
  networks = networkInterfaces,
}) {
  function bind(...addresses) {
    const builder = Endpoint.builder()
    // The minimal preset uses no servers of n0. Without `relay`, nothing outside the local network is used.
    presetMinimal(builder)
    if (relay) {
      const relays = RelayMap.empty()
      relays.insert({ url: relay })
      builder.relayMode(RelayMode.custom(relays))
    }
    builder.secretKey(secretKey)
    builder.alpns([ALPN, PAIR_ALPN, NEAR_ALPN])
    for (const address of addresses) builder.bindAddr(address)
    return builder.bind()
  }

  let endpoint, port
  // Only this computer can reach these sockets, so every phone must use the relay.
  if (onlyRelay) endpoint = await bind('127.0.0.1:0', '[::1]:0')
  else {
    for (port of ports) {
      endpoint = await bind(`0.0.0.0:${port}`).catch(() => null)
      if (endpoint) break
    }
    if (!endpoint) throw new Error('All ports are busy.')
  }
  const id = endpoint.id().toString()
  // The code in the QR code that the laptop shows now. It is only in memory.
  let code = null
  const isValid = () => code !== null && now() < code.until
  // Pairing nearby is on only while a QR code is valid.
  const isNearOn = () => isValid() && code.tries < MAX_TRIES
  // The try that runs now: its connection and the ID of its phone. "saved" when only the answer of the phone is missing.
  let near = null
  function endNear() {
    if (!near || near.saved) return
    const { connection } = near
    near = null
    connection.close(403n, NOT_PAIRED)
  }
  // The answers are not trusted by the phone: iroh checks the key of the laptop after them.
  const finder = onlyRelay
    ? null
    : await answerSearches(findPort, (search, address) => {
        const answer =
          search === 'only-whispers/find/1 ' + id
            ? `only-whispers/here/1 ${id} ${port}`
            : search === 'only-whispers/find-new/1' && isNearOn() && `only-whispers/here-new/1 ${id} ${port} ${cleanName(name)}`
        // The networks last: Windows needs long to list them.
        return answer && isIn(networks(), address) && answer
      }).catch(() => (log({ event: 'search_port_busy' }), null))
  // The open connections and the ID of their phone.
  const open = new Map()

  async function serve(incoming) {
    const { kind, addr } = await incoming.remoteAddr()
    if (kind === 'ip' && !isIn(networks(), hostOf(addr))) return incoming.ignore()
    const connection = await (await incoming.accept()).connect()
    // The iroh handshake proves that the phone holds the secret key of this ID.
    const phone = connection.remoteId().toString()
    if (PAIR_ALPN.equals(connection.alpn())) return pair(connection, phone)
    if (NEAR_ALPN.equals(connection.alpn())) return pairNear(connection, phone)
    if (!isPaired(phone)) return refuse(connection)
    log({ event: 'connected', path: pathOf(connection) })
    open.set(connection, phone)
    for (;;) {
      const stream = await connection.acceptBi().catch(() => null)
      if (!stream) return open.delete(connection)
      // The user can remove the phone while its connection is open.
      if (!isPaired(phone)) return refuse(connection)
      // No reason in the log: the message of an error can hold parts of the data.
      dictation(connection, stream).catch(() => log({ event: connection.closeReason() ? 'cancelled' : 'failed' }))
    }
  }

  function refuse(connection) {
    open.delete(connection)
    log({ event: 'refused' })
    connection.close(403n, Buffer.from('unknown device'))
  }

  // Every device can call this. So it reads nothing when the laptop shows no QR code.
  async function pair(connection, phone) {
    const { send, message } = (isValid() && (await inTime(PAIR_MS, readPairing(connection)).catch(() => null))) || {}
    if (!isValid() || message?.code !== code.text) {
      log({ event: 'pairing_refused' })
      return connection.close(403n, Buffer.from('code not valid'))
    }
    // It works only once.
    code = null
    endNear()
    await addPhone(phone, cleanName(message.name))
    log({ event: 'paired' })
    await send.writeAll(Buffer.from(JSON.stringify({ name: cleanName(name) })))
    await send.finish()
  }

  // Every device in the network can call this too. Only the digits show if it is the phone of the user.
  async function pairNear(connection, phone) {
    if (!isNearOn() || (near && (near.phone !== phone || near.saved))) {
      log({ event: 'pairing_refused' })
      return connection.close(403n, NOT_PAIRED)
    }
    // The laptop needs 35 seconds to see that a connection is lost, so the same phone may try again at once.
    endNear()
    const current = (near = { connection, phone, saved: false })
    const page = new AbortController()
    connection.closed().then(() => page.abort())
    let undo
    try {
      const { send, recv, message: { commit } } = await inTime(PAIR_MS, readPairing(connection))
      if (near !== current || !isNearOn() || !/^[0-9a-f]{64}$/.test(commit)) throw new Error('refused')
      // Each random number that leaves the laptop is one try, also when the phone stops right after it.
      const { ticket } = code
      code.tries++
      const own = randomBytes(16).toString('hex')
      await sendMessage(send, { random: own })
      const { random } = await inTime(PAIR_MS, readMessage(recv))
      if (!/^[0-9a-f]{32}$/.test(random) || commitOf(random) !== commit) throw new Error('refused')
      const gone = new Promise((_, fail) => page.signal.addEventListener('abort', () => fail(new Error('gone'))))
      const [message] = await inTime(
        compareMs,
        Promise.race([
          gone,
          Promise.all([
            readMessage(recv),
            isSame(pairingDigits(phone, id, random, own), page.signal).then((answer) => {
              if (!answer) throw new Error('refused')
            }),
          ]),
        ]),
      )
      if (near !== current) throw new Error('refused')
      const phoneName = cleanName(message.name)
      undo = await addPhone(phone, phoneName)
      current.saved = true
      code = null
      await sendMessage(send, { name: cleanName(name), ticket })
      const reason = await inTime(LOST_MS, connection.closed()).catch(() => '')
      if (reason.includes('cancelled')) throw new Error('cancelled')
      const sure = reason.includes('peer: paired')
      log({ event: sure ? 'paired' : 'pairing_unsure' })
      showResult(sure ? 'paired' : 'unsure', phoneName)
    } catch {
      // Null when the laptop itself stops this try.
      const reason = near === current ? connection.closeReason() : null
      const isLost = reason !== null && !reason.includes('cancelled')
      // Message 5 is on its way, and nobody knows if the phone has it. The user confirmed on both sides, so keep the phone.
      if (current.saved && isLost) {
        log({ event: 'pairing_unsure' })
        return showResult('unsure')
      }
      await undo?.()
      log({ event: 'pairing_refused' })
      // Not when a new try takes its place, or when the page is closed.
      if (near === current) showResult(isLost ? 'lost' : 'not paired')
    } finally {
      page.abort()
      connection.close(403n, NOT_PAIRED)
      if (near === current) near = null
    }
  }

  async function dictation(connection, { send, recv }) {
    const started = performance.now()
    const header = await readHeader(recv)
    // Read it to the end, also for an error. The phone reads the answer only after Stop.
    const audio = await readSound(recv)
    const reply = !header
      ? { error: 'failed' }
      : !audio
        ? { error: 'too_long' }
        : await answer(header, audio).catch(() => ({ error: 'failed' }))
    // The user tapped Stop, so the text must not get lost. Only a cancel deletes it.
    const forget = !reply.error && !isCancelled(connection) && (await save(reply.text))
    const delivered = await deliver(send, reply)
    const path = pathOf(connection)
    const ms = Math.round(performance.now() - started)
    // The phone closes the connection right after the answer. Only then it is clear if the user tapped Cancel.
    if (delivered) await connection.closed()
    if (isCancelled(connection)) {
      if (forget) await forget()
      return log({ event: 'cancelled' })
    }
    log({
      event: reply.error ? 'failed' : delivered ? 'answered' : 'kept',
      path,
      audioBytes: audio?.length,
      ms,
    })
  }

  // When the history has a problem, the phone still gets the text.
  async function save(text) {
    try {
      return await keep(text)
    } catch {
      return null
    }
  }

  const accepting = (async () => {
    for (;;) {
      const incoming = await endpoint.acceptNext()
      if (!incoming) return
      serve(incoming).catch(() => log({ event: 'failed' }))
    }
  })()

  return {
    endpoint,
    // The text for a new QR code. The last one stops working.
    pairingLink() {
      const address = new EndpointAddr(endpoint.id(), relay, onlyRelay ? [] : endpoint.addr().directAddresses().filter((address) => isIn(networks(), hostOf(address))))
      const ticket = EndpointTicket.fromAddr(address).toString()
      code = { text: randomBytes(16).toString('hex'), ticket, until: now() + CODE_MS, tries: 0 }
      return `onlywhispers://pair#${ticket}.${code.text}`
    },
    stopPairing() {
      code = null
      endNear()
    },
    // Call it after the user removed a phone from the list.
    closeRemovedPhones() {
      for (const [connection, phone] of open) if (!isPaired(phone)) refuse(connection)
    },
    async close() {
      finder?.close()
      await endpoint.close()
      await accepting
    },
  }
}

const NOT_PAIRED = Buffer.from('not paired')
const sha256 = (text) => createHash('sha256').update(text).digest()
export const commitOf = (random) => sha256(random).toString('hex')

// The 6 digits on both screens. The IDs must come from the connection, never from a message.
export function pairingDigits(phoneId, laptopId, phoneRandom, laptopRandom) {
  const hash = sha256(`only-whispers/pair-near/1 ${phoneId} ${laptopId} ${phoneRandom} ${laptopRandom}`)
  return String(hash.readUInt32BE() % 1_000_000).padStart(6, '0')
}

async function readPairing(connection) {
  const { send, recv } = await connection.acceptBi()
  return { send, recv, message: await readMessage(recv) }
}

export async function readMessage(recv) {
  const size = Buffer.from(await recv.readExact(4)).readUInt32BE()
  if (size > MAX_HEADER) throw new Error('too big')
  return JSON.parse(Buffer.from(await recv.readExact(size)).toString('utf8'))
}

export async function sendMessage(send, message) {
  const bytes = Buffer.from(JSON.stringify(message))
  const size = Buffer.alloc(4)
  size.writeUInt32BE(bytes.length)
  await send.writeAll(Buffer.concat([size, bytes]))
}

const hostOf = (address) => address.slice(0, address.lastIndexOf(':'))

// True for a device in one of the IPv4 networks of this laptop. A firewall rule can let in more than that.
// A VPN tunnel does not count. It has no MAC address.
function isIn(networks, address) {
  const own = new BlockList()
  for (const { family, cidr, mac, internal } of Object.values(networks).flat()) {
    const [network, bits] = cidr.split('/')
    if (family === 'IPv4' && (internal || mac !== '00:00:00:00:00:00')) own.addSubnet(network, Number(bits))
  }
  return own.check(address)
}

function inTime(ms, work) {
  let timer
  const late = new Promise((_, fail) => (timer = setTimeout(fail, ms, new Error('late'))))
  return Promise.race([work, late]).finally(() => clearTimeout(timer))
}

// The name comes from another device.
export const cleanName = (name) =>
  String(name ?? '').replace(/\p{C}/gu, '').trim().slice(0, MAX_NAME) || 'No name'

// True when the phone has the whole answer.
async function deliver(send, reply) {
  try {
    await send.writeAll(Buffer.from(JSON.stringify(reply)))
    await send.finish()
    return (await send.stopped()) === null
  } catch {
    return false
  }
}

// The phone closes the connection with code 1 and this word. A lost connection has another reason.
const isCancelled = (connection) => connection.closeReason()?.includes('cancelled') ?? false

// The header, or null when this program cannot use the message.
async function readHeader(recv) {
  const size = Buffer.from(await recv.readExact(4)).readUInt32BE()
  if (size > MAX_HEADER) return null
  const bytes = Buffer.from(await recv.readExact(size))
  try {
    const header = JSON.parse(bytes.toString('utf8'))
    const { v, audio, rate, channels } = header
    return v === 1 && audio === 'pcm_s16le' && rate === 16000 && channels === 1 ? header : null
  } catch {
    return null
  }
}

// The sound, or null when it is too long. It throws when the connection ends before the user taps Stop.
async function readSound(recv) {
  const parts = []
  let size = 0
  for (;;) {
    const part = await recv.read(65_536)
    if (part.length === 0) return size > MAX_AUDIO ? null : Buffer.concat(parts)
    size += part.length
    if (size <= MAX_AUDIO) parts.push(part)
  }
}

// The phone asks the whole hotspot. Silent when `answerTo` returns nothing.
async function answerSearches(findPort, answerTo) {
  const socket = createSocket('udp4')
  socket.on('message', (message, phone) => {
    const answer = answerTo(message.toString(), phone.address)
    if (answer) socket.send(answer, phone.port, phone.address, () => {})
  })
  await new Promise((done, fail) => socket.once('error', fail).bind(findPort, '0.0.0.0', done))
  // A network that goes away must not stop the program.
  socket.on('error', () => {})
  return socket
}

// "direct" or "relay", with the round trip time. No address, because the log must not hold one.
export function pathOf(connection) {
  const path = connection.paths().find((item) => item.isSelected)
  return path ? `${path.isRelay ? 'relay' : 'direct'} ${Math.round(path.rttMs)}ms` : 'none'
}
