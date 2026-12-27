import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { fork } from 'node:child_process'
import { createSocket } from 'node:dgram'
import { Endpoint, EndpointAddr, EndpointTicket, SecretKey, presetMinimal } from '@number0/iroh'
import { ALPN, PAIR_ALPN, cleanName, startReceiver } from './receiver.mjs'

const PORT = 42258
const FIND_PORT = 42259
let clock = 0
const laptopKey = SecretKey.generate()
const laptopId = laptopKey.public()
const pairedKey = SecretKey.generate()
const paired = new Set([pairedKey.public().toString()])
const log = []
const sounds = []
const names = []
// The history of the laptop.
const texts = []
let historyWorks = true
let answerMs = 0
let answerText = 'hello test'
const sleep = (ms) => new Promise((done) => setTimeout(done, ms))
let laptop

before(async () => {
  laptop = await startReceiver({
    secretKey: laptopKey.toBytes(),
    name: 'My laptop',
    isPaired: (id) => paired.has(id),
    addPhone: (id, name) => (paired.add(id), names.push(name)),
    now: () => clock,
    answer: async (header, audio) => {
      sounds.push({ header, bytes: audio.length })
      await sleep(answerMs)
      return { text: answerText, language: 'en' }
    },
    keep: async (text) => {
      if (!historyWorks) throw new Error('no history')
      texts.push(text)
      return async () => texts.pop()
    },
    log: (entry) => log.push(entry),
    ports: [PORT],
    findPort: FIND_PORT,
  })
})
after(() => laptop.close())

const HEADER = JSON.stringify({ v: 1, audio: 'pcm_s16le', rate: 16000, channels: 1, language: 'auto' })

async function connected(key, use, alpn = ALPN) {
  const builder = Endpoint.builder()
  presetMinimal(builder)
  builder.secretKey(key.toBytes())
  const phone = await builder.bind()
  try {
    return await use(await phone.connect(new EndpointAddr(laptopId, null, [`127.0.0.1:${PORT}`]), alpn))
  } finally {
    await phone.close()
  }
}

async function send(connection, header = HEADER, parts = 100) {
  try {
    const { send, recv } = await connection.openBi()
    const size = Buffer.alloc(4)
    size.writeUInt32BE(Buffer.byteLength(header))
    const sending = (async () => {
      await send.writeAll(Buffer.concat([size, Buffer.from(header)]))
      for (let i = 0; i < parts; i++) await send.writeAll(Buffer.alloc(3200, i))
      await send.finish()
    })()
    // The laptop can answer before it has all the sound.
    sending.catch(() => {})
    return JSON.parse(Buffer.from(await recv.readToEnd(4096)).toString('utf8'))
  } catch (error) {
    throw new Error(connection.closeReason() ?? error.message)
  }
}

const dictate = (key, ...message) => connected(key, (connection) => send(connection, ...message))

// Like a phone that scanned a QR code. Sends the text as it is.
const pair = (key, message) =>
  connected(key, async (connection) => {
    try {
      const { send, recv } = await connection.openBi()
      const size = Buffer.alloc(4)
      size.writeUInt32BE(Buffer.byteLength(message))
      await send.writeAll(Buffer.concat([size, Buffer.from(message)]))
      await send.finish()
      return JSON.parse(Buffer.from(await recv.readToEnd(4096)).toString('utf8'))
    } catch (error) {
      throw new Error(connection.closeReason() ?? error.message)
    }
  }, PAIR_ALPN)
const newCode = () => laptop.pairingLink().split('.').at(-1)
const REFUSED = /code not valid/

test('a new phone pairs with the code and can then dictate', async () => {
  const key = SecretKey.generate()
  const [, ticket, code] = laptop.pairingLink().match(/^onlywhispers:\/\/pair#([a-z0-9]+)\.([0-9a-f]{32})$/)
  assert.equal(EndpointTicket.fromString(ticket).endpointAddr().id().toString(), laptopId.toString())
  assert.deepEqual(await pair(key, JSON.stringify({ code, name: 'Pixel <b>8</b>\n' })), { name: 'My laptop' })
  assert.equal(names.at(-1), 'Pixel <b>8</b>')
  assert.equal((await dictate(key)).text, 'hello test')
})

test('a used code is refused', async () => {
  const message = JSON.stringify({ code: newCode(), name: 'Pixel' })
  await pair(SecretKey.generate(), message)
  await assert.rejects(pair(SecretKey.generate(), message), REFUSED)
})

test('a code works for 5 minutes, not longer', async () => {
  const message = () => JSON.stringify({ code: newCode(), name: 'Pixel' })
  const good = message()
  clock += 5 * 60_000 - 1
  assert.deepEqual(await pair(SecretKey.generate(), good), { name: 'My laptop' })
  const old = message()
  clock += 5 * 60_000
  await assert.rejects(pair(SecretKey.generate(), old), REFUSED)
})

test('a new QR code or a closed page makes the last code invalid', async () => {
  const old = JSON.stringify({ code: newCode(), name: 'Pixel' })
  const last = JSON.stringify({ code: newCode(), name: 'Pixel' })
  await assert.rejects(pair(SecretKey.generate(), old), REFUSED)
  laptop.stopPairing()
  await assert.rejects(pair(SecretKey.generate(), last), REFUSED)
})

test('a wrong code is refused, saves no phone and does not use up the right one', async () => {
  const code = newCode()
  const count = names.length
  for (const wrong of [JSON.stringify({ code: '0'.repeat(32) }), '{}', 'null', 'no json', 'x'.repeat(5000)])
    await assert.rejects(pair(SecretKey.generate(), wrong), REFUSED)
  assert.equal(names.length, count)
  await pair(SecretKey.generate(), JSON.stringify({ code, name: 'Pixel' }))
  assert.equal(names.length, count + 1)
})

test('two phones with the same code: only one is paired', async () => {
  const message = JSON.stringify({ code: newCode(), name: 'Pixel' })
  const count = names.length
  const results = await Promise.allSettled([1, 2, 3].map(() => pair(SecretKey.generate(), message)))
  assert.equal(results.filter((result) => result.status === 'fulfilled').length, 1)
  assert.equal(names.length, count + 1)
})

test('a name from another device is cut and cleaned', () => {
  assert.equal(cleanName('a\u0000\u202eb'.padEnd(100, 'c')).length, 60)
  assert.equal(cleanName('a\u0000\u202eb'), 'ab')
  assert.equal(cleanName(undefined), 'No name')
})

test('a paired phone gets the text', async () => {
  assert.deepEqual(await dictate(pairedKey), { text: 'hello test', language: 'en' })
  assert.equal(sounds.at(-1).bytes, 320000)
  assert.equal(sounds.at(-1).header.language, 'auto')
})

// Sends the whole sound and closes the connection after `ms`, before the phone has read the answer.
const leave = (ms, code, reason) =>
  connected(pairedKey, async (connection) => {
    const { send, recv } = await connection.openBi()
    const size = Buffer.alloc(4)
    size.writeUInt32BE(HEADER.length)
    await send.writeAll(Buffer.concat([size, Buffer.from(HEADER), Buffer.alloc(32000)]))
    await send.finish()
    await send.stopped()
    await sleep(ms)
    connection.close(code, Buffer.from(reason))
    return recv
  })

test('the text of a normal dictation is in the history', async () => {
  const count = texts.length
  await dictate(pairedKey)
  await sleep(100)
  assert.equal(texts.length, count + 1)
  assert.equal(log.at(-1).event, 'answered')
})

test('cancel after Stop: no text in the history', async () => {
  const count = texts.length
  answerMs = 500
  await leave(100, 1n, 'cancelled')
  await sleep(700)
  answerMs = 0
  assert.equal(log.at(-1).event, 'cancelled')
  assert.equal(texts.length, count)
})

test('cancel while the answer is on its way: the text is deleted from the history', async () => {
  const count = texts.length
  // The phone does not read it, so the laptop cannot finish sending it.
  answerText = 'x'.repeat(5_000_000)
  const phone = leave(700, 1n, 'cancelled')
  for (let i = 0; i < 60 && texts.length === count; i++) await sleep(10)
  answerText = 'hello test'
  assert.equal(texts.length, count + 1)
  await phone
  await sleep(200)
  assert.equal(texts.length, count)
})

test('cancel right after the answer: the text is deleted from the history', async () => {
  const count = texts.length
  for (let i = 0; i < 20; i++)
    await connected(pairedKey, async (connection) => {
      await send(connection, HEADER, 1)
      connection.close(1n, Buffer.from('cancelled'))
    })
  await sleep(200)
  assert.equal(texts.length, count)
})

test('the history does not work: the phone still gets the text', { timeout: 10_000 }, async () => {
  historyWorks = false
  try {
    assert.equal((await dictate(pairedKey)).text, 'hello test')
  } finally {
    historyWorks = true
  }
})

test('the phone leaves after Stop without a cancel: the text is in the history', async () => {
  const count = texts.length
  answerMs = 500
  await leave(100, 0n, '')
  await sleep(700)
  answerMs = 0
  assert.equal(log.at(-1).event, 'kept')
  assert.equal(texts.length, count + 1)
})

// Starts a phone that sends sound, then kills it. Nothing tells the laptop that the phone is gone.
async function cutConnection(when) {
  const key = Buffer.from(pairedKey.toBytes()).toString('hex')
  const phone = fork(new URL('./dying-phone.mjs', import.meta.url), [PORT, laptopId.toString(), key, when])
  await new Promise((done) => phone.once('message', done))
  phone.kill()
}

// One test for both, because iroh needs 30 to 35 seconds to see that a phone is gone.
test('connection cut: after Stop the text is kept, before Stop the sound is thrown away', { timeout: 60_000 }, async () => {
  const textCount = texts.length
  const soundCount = sounds.length
  const cancelled = () => log.filter((entry) => entry.event === 'cancelled').length
  const before = cancelled()
  // This text is ready when the laptop knows already that the phone is gone.
  answerMs = 40_000
  await cutConnection('after')
  await sleep(500)
  answerMs = 0
  await cutConnection('before')
  await sleep(37_000)
  assert.equal(cancelled(), before + 1)
  assert.equal(sounds.length, soundCount + 1)
  assert.equal(texts.length, textCount)
  await sleep(4_000)
  assert.equal(texts.length, textCount + 1)
})

test('an unknown phone is refused and its sound is not used', async () => {
  const count = sounds.length
  await assert.rejects(dictate(SecretKey.generate()), /unknown device/)
  assert.equal(sounds.length, count)
})

test('a phone that is removed gets no more answers on its open connection', async () => {
  const key = SecretKey.generate()
  const id = key.public().toString()
  paired.add(id)
  await connected(key, async (connection) => {
    assert.equal((await send(connection)).text, 'hello test')
    paired.delete(id)
    await assert.rejects(send(connection), /unknown device/)
  })
})

test('a removed phone loses its open connection at once', async () => {
  const key = SecretKey.generate()
  const id = key.public().toString()
  const count = sounds.length
  paired.add(id)
  answerMs = 1000
  const answer = assert.rejects(dictate(key), /unknown device/)
  while (sounds.length === count) await sleep(10)
  paired.delete(id)
  laptop.closeRemovedPhones()
  await answer
  answerMs = 0
})

test('an error early in a long dictation: the phone can send all the sound and then gets the answer', { timeout: 20_000 }, async () => {
  const answer = await connected(pairedKey, async (connection) => {
    const { send, recv } = await connection.openBi()
    const header = HEADER.replace('"v":1', '"v":2')
    const size = Buffer.alloc(4)
    size.writeUInt32BE(header.length)
    await send.writeAll(Buffer.concat([size, Buffer.from(header)]))
    // Two minutes of sound. iroh takes only about 39 seconds when the laptop does not read.
    for (let i = 0; i < 120; i++)
      assert.ok(await Promise.race([send.writeAll(Buffer.alloc(32000)).then(() => true), sleep(5000)]), 'stuck after ' + i + ' s of sound')
    await send.finish()
    return JSON.parse(Buffer.from(await recv.readToEnd(4096)).toString('utf8'))
  })
  assert.deepEqual(answer, { error: 'failed' })
})

test('a message that the laptop cannot use gets an answer', { timeout: 60_000 }, async () => {
  const count = sounds.length
  assert.deepEqual(await dictate(pairedKey, 'x'.repeat(5000)), { error: 'failed' })
  assert.deepEqual(await dictate(pairedKey, 'no json'), { error: 'failed' })
  assert.deepEqual(await dictate(pairedKey, HEADER.replace('pcm_s16le', 'mp3')), { error: 'failed' })
  assert.deepEqual(await dictate(pairedKey, HEADER.replace('"v":1', '"v":2')), { error: 'failed' })
  assert.deepEqual(await dictate(pairedKey, HEADER, 6001), { error: 'too_long' })
  assert.equal(sounds.length, count)
})

test('the laptop takes the next port when the first one is busy', async () => {
  const busy = createSocket('udp4')
  await new Promise((done) => busy.bind(PORT + 4, '0.0.0.0', done))
  const key = SecretKey.generate()
  const second = await startReceiver({
    secretKey: key.toBytes(),
    isPaired: () => false,
    answer: async () => ({}),
    log: () => {},
    ports: [PORT + 4, PORT + 5],
    findPort: FIND_PORT + 5,
  })
  try {
    const id = key.public().toString()
    assert.equal(await find(id, FIND_PORT + 5), `only-whispers/here/1 ${id} ${PORT + 5}`)
  } finally {
    await second.close()
    busy.close()
  }
})

test('the laptop works without the search port', async () => {
  const busy = createSocket('udp4')
  await new Promise((done) => busy.bind(FIND_PORT + 2, '0.0.0.0', done))
  try {
    const second = await startReceiver({
      secretKey: SecretKey.generate().toBytes(),
      isPaired: () => false,
      answer: async () => ({}),
      log: () => {},
      ports: [PORT + 2],
      findPort: FIND_PORT + 2,
    })
    await second.close()
  } finally {
    busy.close()
  }
})

test('the phone refuses another computer at the address of the laptop', async () => {
  const builder = Endpoint.builder()
  presetMinimal(builder)
  const phone = await builder.bind()
  const wrong = new EndpointAddr(SecretKey.generate().public(), null, [`127.0.0.1:${PORT}`])
  const result = await Promise.race([
    phone.connect(wrong, ALPN).then(() => 'connected', () => 'refused'),
    new Promise((done) => setTimeout(() => done('no connection'), 3000)),
  ])
  await phone.close()
  assert.notEqual(result, 'connected')
})

test('no relay and no address service is used', () => {
  assert.equal(laptop.endpoint.addr().relayUrl(), null)
  assert.deepEqual(laptop.endpoint.homeRelayStatus(), [])
})

function find(id, port = FIND_PORT) {
  return new Promise((done) => {
    const socket = createSocket('udp4')
    const timer = setTimeout(() => (socket.close(), done(null)), 700)
    socket.on('message', (message) => (clearTimeout(timer), socket.close(), done(message.toString())))
    socket.send('only-whispers/find/1 ' + id, port, '127.0.0.1')
  })
}

test('the laptop answers a search for its own ID only', async () => {
  assert.equal(await find(laptopId.toString()), `only-whispers/here/1 ${laptopId} ${PORT}`)
  assert.equal(await find(SecretKey.generate().public().toString()), null)
})

test('the log has no text, name, key, ID or address', () => {
  const text = JSON.stringify(log)
  assert.match(text, /answered/)
  assert.match(text, /paired/)
  assert.doesNotMatch(text, /hello|Pixel|My laptop|127\.0\.0\.1|[0-9a-f]{16}/)
})
