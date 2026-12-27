// Pairing nearby: the laptop side, with real iroh on this computer. Part of these tests plays somebody in the middle.
import { test, before, after, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { createSocket } from 'node:dgram'
import { networkInterfaces } from 'node:os'
import { Endpoint, EndpointAddr, EndpointTicket, SecretKey, presetMinimal } from '@number0/iroh'
import { NEAR_ALPN, commitOf, pairingDigits, readMessage, sendMessage, startReceiver } from './receiver.mjs'

const PORT = 42268
const FIND_PORT = 42269
const laptopKey = SecretKey.generate()
const laptopId = laptopKey.public().toString()
const sleep = (ms) => new Promise((done) => setTimeout(done, ms))
let clock = 0
let laptop
let phones
let results
let log
let saving
let networks
// What the laptop shows now, and the click of its user.
let screen

before(async () => {
  laptop = await startReceiver({
    secretKey: laptopKey.toBytes(),
    name: 'My laptop',
    isPaired: (id) => phones.has(id),
    addPhone: (id, name) => {
      if (!saving) throw new Error('disk full')
      const old = new Map(phones)
      phones.set(id, name)
      return () => (phones = old)
    },
    isSame: (digits, signal) =>
      new Promise((done) => {
        screen = { digits, click: done }
        signal.addEventListener('abort', () => (screen = null))
      }),
    showResult: (result, name) => results.push(name ? `${result} ${name}` : result),
    answer: async () => ({ text: 'hello test' }),
    keep: async () => null,
    now: () => clock,
    log: (entry) => log.push(entry.event),
    ports: [PORT],
    findPort: FIND_PORT,
    compareMs: 2000,
    networks: () => networks,
  })
})
after(() => laptop.close())
beforeEach(() => {
  phones = new Map()
  results = []
  log = []
  saving = true
  networks = networkInterfaces()
  screen = null
  laptop.pairingLink()
})

const until = async (what) => {
  for (let i = 0; i < 300; i++) {
    const value = what()
    if (value) return value
    await sleep(10)
  }
  throw new Error('It did not happen: ' + what)
}

// A phone that is open until `use` ends. use(connection, send, recv)
async function phone(key, use) {
  return connect(key, async (connection) => {
    const { send, recv } = await connection.openBi()
    return use(connection, send, recv)
  })
}
async function connect(key, use) {
  const builder = Endpoint.builder()
  presetMinimal(builder)
  builder.secretKey(key.toBytes())
  const endpoint = await builder.bind()
  try {
    return await use(await endpoint.connect(new EndpointAddr(laptopKey.public(), null, [`127.0.0.1:${PORT}`]), NEAR_ALPN))
  } finally {
    await endpoint.close()
  }
}

// The first three messages, like the real phone. Returns the digits of the phone.
async function start(key, send, recv) {
  const own = randomBytes(16).toString('hex')
  await sendMessage(send, { commit: commitOf(own) })
  const { random } = await readMessage(recv)
  await sendMessage(send, { random: own })
  return pairingDigits(key.public().toString(), laptopId, own, random)
}
const refused = async (connection) => assert.match(await connection.closed(), /not paired.*403/)
// Not only later, when some time limit is over.
const refusedAtOnce = (connection) => Promise.race([refused(connection), sleep(1000).then(() => assert.fail('not refused at once'))])
const newKey = () => SecretKey.generate()
const idOf = (key) => key.public().toString()

test('the example in the contract', () => {
  const own = 'a481bfbf4b0640f280161404f64f4a03'
  assert.equal(commitOf(own), '303768504126eb3d1c6d3c6b9ccd07395ed5ebd69115a4528f887afee42551a8')
  assert.equal(pairingDigits('1f'.repeat(32), '2e'.repeat(32), own, '00112233445566778899aabbccddeeff'), '066487')
})

test('both sides confirm: both have the same digits, the phone is saved and gets the ticket', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    const digits = await start(key, send, recv)
    assert.equal((await until(() => screen)).digits, digits)
    await sendMessage(send, { name: 'Pixel\n<b>8</b>' })
    await sleep(100)
    assert.equal(phones.size, 0, 'nothing is saved before the click on the laptop')
    screen.click(true)
    const { name, ticket } = await readMessage(recv)
    assert.equal(name, 'My laptop')
    assert.equal(EndpointTicket.fromString(ticket).endpointAddr().id().toString(), laptopId)
    connection.close(0n, Buffer.from('paired'))
  })
  await until(() => results.length)
  assert.deepEqual(results, ['paired Pixel<b>8</b>'])
  assert.deepEqual([...phones], [[idOf(key), 'Pixel<b>8</b>']])
  assert.deepEqual(log, ['paired'])
  assert.equal(screen, null)
})

test('the laptop confirms first, the phone later', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    ;(await until(() => screen)).click(true)
    await sleep(100)
    assert.equal(phones.size, 0)
    await sendMessage(send, { name: 'Pixel' })
    await readMessage(recv)
    connection.close(0n, Buffer.from('paired'))
  })
  await until(() => results.length)
  assert.equal(phones.size, 1)
})

test('the laptop says "They don\'t match": refused, nothing is saved', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    await sendMessage(send, { name: 'Pixel' })
    ;(await until(() => screen)).click(false)
    await refused(connection)
  })
  await until(() => results.length)
  assert.deepEqual(results, ['not paired'])
  assert.equal(phones.size, 0)
})

test('only one side confirms: refused after the time is over, nothing is saved', async () => {
  for (const side of ['phone', 'laptop']) {
    const key = newKey()
    await phone(key, async (connection, send, recv) => {
      await start(key, send, recv)
      if (side === 'phone') await sendMessage(send, { name: 'Pixel' })
      else (await until(() => screen)).click(true)
      await refused(connection)
    })
  }
  await until(() => results.length === 2)
  assert.deepEqual(results, ['not paired', 'not paired'])
  assert.equal(phones.size, 0)
})

test('the phone cancels during the comparison: the digits go away at once', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    await until(() => screen)
    connection.close(1n, Buffer.from('cancelled'))
    await until(() => screen === null && results.length)
  })
  assert.deepEqual(results, ['not paired'])
})

test('the phone cancels after message 5: the list is as before, also with an older entry of this phone', async () => {
  const key = newKey()
  phones.set(idOf(key), 'Old name')
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    await sendMessage(send, { name: 'New name' })
    ;(await until(() => screen)).click(true)
    await readMessage(recv)
    assert.equal(phones.get(idOf(key)), 'New name')
    connection.close(1n, Buffer.from('cancelled'))
  })
  await until(() => results.length)
  assert.deepEqual(results, ['not paired'])
  assert.deepEqual([...phones], [[idOf(key), 'Old name']])
})

test('the end is not clear after message 5: the phone stays in the list, and the user hears it', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    await sendMessage(send, { name: 'Pixel' })
    ;(await until(() => screen)).click(true)
    await readMessage(recv)
    // The phone ends without "paired" and without "cancelled".
    connection.close(0n, Buffer.from(''))
  })
  await until(() => results.length)
  assert.deepEqual(results, ['unsure Pixel'])
  assert.equal(phones.size, 1)
  assert.deepEqual(log, ['pairing_unsure'])
})

test('the laptop cannot save: refused, no message 5', async () => {
  saving = false
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    await sendMessage(send, { name: 'Pixel' })
    ;(await until(() => screen)).click(true)
    await assert.rejects(readMessage(recv))
    await refused(connection)
  })
  assert.equal(phones.size, 0)
})

test('off without a QR code, after 5 minutes and after the page is closed', async () => {
  const isRefused = () => connect(newKey(), refusedAtOnce)
  clock += 5 * 60_000
  await isRefused()
  laptop.pairingLink()
  laptop.stopPairing()
  await isRefused()
  assert.equal(screen, null)
})

test('closing the page ends an open comparison', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    await until(() => screen)
    laptop.stopPairing()
    await refusedAtOnce(connection)
  })
  await until(() => screen === null)
  assert.equal(phones.size, 0)
})

test('a comparison that has started may finish after the 5 minutes', async () => {
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await start(key, send, recv)
    clock += 5 * 60_000
    await sendMessage(send, { name: 'Pixel' })
    ;(await until(() => screen)).click(true)
    await readMessage(recv)
    connection.close(0n, Buffer.from('paired'))
  })
  await until(() => results.length)
  assert.equal(phones.size, 1)
})

test('a second phone is refused while the first one goes on. The same phone again takes its own place', async () => {
  const key = newKey()
  await phone(key, async (first, send, recv) => {
    await start(key, send, recv)
    const old = await until(() => screen)
    await connect(newKey(), refusedAtOnce)
    assert.equal(screen, old)
    await phone(key, async (connection, send, recv) => {
      const digits = await start(key, send, recv)
      await until(() => screen && screen !== old)
      assert.equal(screen.digits, digits)
      await refused(first)
      // A click on the old digits changes nothing.
      old.click(true)
      await sendMessage(send, { name: 'Pixel' })
      await sleep(100)
      assert.equal(phones.size, 0)
      screen.click(true)
      await readMessage(recv)
      connection.close(0n, Buffer.from('paired'))
    })
  })
  await until(() => results.length)
  assert.deepEqual(results, ['paired Pixel'])
})

test('a stranger has 5 tries for each QR code, also when they stop before the digits', async () => {
  const stopEarly = () => phone(newKey(), async (connection, send, recv) => {
    await sendMessage(send, { commit: commitOf('x') })
    await readMessage(recv)
    connection.close(0n, Buffer.from(''))
  })
  for (let i = 0; i < 5; i++) {
    await until(() => stopEarly().then(() => true, () => false))
    await sleep(50)
  }
  await assert.rejects(stopEarly())
  assert.equal(await search('only-whispers/find-new/1'), null, 'and it does not answer the open search any more')
  assert.match(await search('only-whispers/find/1 ' + laptopId), /here\/1/)
  laptop.pairingLink()
  await stopEarly()
})

test('wrong messages are refused', async () => {
  for (const message of [{}, { commit: 'A'.repeat(64) }, { commit: 1 }, { commit: 'a'.repeat(5000) }]) {
    await phone(newKey(), async (connection, send) => {
      await sendMessage(send, message)
      await refused(connection)
    })
    await sleep(50)
  }
  assert.equal(screen, null)
})

async function search(text) {
  const socket = createSocket('udp4')
  try {
    return await new Promise((done) => {
      socket.on('message', (message) => done(message.toString()))
      socket.send(text, FIND_PORT, '127.0.0.1')
      setTimeout(done, 300, null)
    })
  } finally {
    socket.close()
  }
}

test('the open search gets an answer only while a QR code is valid', async () => {
  assert.equal(await search('only-whispers/find-new/1'), `only-whispers/here-new/1 ${laptopId} ${PORT} My laptop`)
  assert.equal(await search('only-whispers/find-new/2'), null)
  laptop.stopPairing()
  assert.equal(await search('only-whispers/find-new/1'), null)
})

test('the QR code holds only addresses of the own networks', async () => {
  const hosts = () => EndpointTicket.fromString(laptop.pairingLink().match(/#(.+)\./)[1]).endpointAddr().directAddresses().map((a) => a.split(':')[0])
  const own = Object.values(networks).flat().filter((n) => n.family === 'IPv4' && n.mac !== '00:00:00:00:00:00').map((n) => n.address)
  assert.ok(hosts().length > 0)
  assert.deepEqual(hosts().filter((host) => !own.includes(host)), [])
  networks = {}
  assert.deepEqual(hosts(), [])
})

test('a device outside the networks of this laptop gets no answer and no connection', async () => {
  // Now the laptop is only in this network, and the phone of the test (127.0.0.1) is outside.
  const wifi = { family: 'IPv4', cidr: '192.0.2.10/24', mac: '02:00:00:00:00:01' }
  networks = { wifi: [wifi] }
  assert.equal(await search('only-whispers/find-new/1'), null)
  assert.equal(await search('only-whispers/find/1 ' + laptopId), null)
  const connected = phone(newKey(), async () => true)
  connected.catch(() => {})
  assert.equal(await Promise.race([connected, sleep(1500)]), undefined, 'the laptop accepts the connection')
  networks = { wifi: [wifi], vpn: [{ family: 'IPv4', cidr: '127.0.0.1/8', mac: '00:00:00:00:00:00', internal: false }] }
  assert.equal(await search('only-whispers/find-new/1'), null, 'a VPN is not an own network')
  networks = { wifi: [wifi], usb: [{ family: 'IPv4', cidr: '127.0.0.1/8', mac: '02:00:00:00:00:02' }] }
  assert.match(await search('only-whispers/find-new/1'), /here-new/, 'the second network counts too')
})

// --- Somebody in the middle. They want the laptop to show the digits that the real phone shows. ---

// Tries random numbers until the digits are right. The tests want only 4 of the 6 digits: 10,000 tries take less than a
// second. For all 6 a stranger needs 100 times longer, and that is also possible in the 10 seconds.
function findRandom(isRight) {
  for (let i = 0; i < 1_000_000; i++) {
    const random = i.toString(16).padStart(32, '0')
    if (isRight(random)) return random
  }
  throw new Error('not found')
}

test('somebody in the middle cannot choose their number after they saw the one of the laptop', async () => {
  const wanted = '1234'
  const key = newKey()
  await phone(key, async (connection, send, recv) => {
    await sendMessage(send, { commit: commitOf(randomBytes(16).toString('hex')) })
    const { random } = await readMessage(recv)
    const chosen = findRandom((own) => pairingDigits(idOf(key), laptopId, own, random) .startsWith(wanted))
    await sendMessage(send, { random: chosen }).catch(() => {})
    await Promise.race([connection.closed(), until(() => screen).catch(() => {})])
    assert.ok(!screen?.digits.startsWith(wanted), 'the laptop shows the digits that the stranger wanted')
    await refused(connection)
  })
})

test('somebody in the middle who passes on the messages of the real phone gets other digits', async () => {
  // The real phone talks to the stranger, and the stranger to the laptop, with their own key.
  const phoneId = idOf(newKey())
  const strangerForPhone = idOf(newKey())
  const stranger = newKey()
  await phone(stranger, async (connection, send, recv) => {
    const phoneRandom = randomBytes(16).toString('hex')
    await sendMessage(send, { commit: commitOf(phoneRandom) })
    const { random } = await readMessage(recv)
    await sendMessage(send, { random: phoneRandom })
    const onPhone = pairingDigits(phoneId, strangerForPhone, phoneRandom, random)
    assert.notEqual((await until(() => screen)).digits, onPhone)
  })
})
