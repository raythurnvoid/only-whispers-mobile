// A phone for the tests. It sends sound and then waits, so the test can kill it: that is a lost connection.
// Arguments: port and ID of the laptop, secret key of the phone, "before" or "after" (the end of the sound).
import { Endpoint, EndpointAddr, EndpointId, presetMinimal } from '@number0/iroh'

const [port, laptop, key, when] = process.argv.slice(2)
const builder = Endpoint.builder()
presetMinimal(builder)
builder.secretKey(Buffer.from(key, 'hex'))
const phone = await builder.bind()
const address = new EndpointAddr(EndpointId.fromString(laptop), null, [`127.0.0.1:${port}`])
const connection = await phone.connect(address, Buffer.from('only-whispers/dictation/1'))
const { send } = await connection.openBi()
const header = Buffer.from(JSON.stringify({ v: 1, audio: 'pcm_s16le', rate: 16000, channels: 1, language: 'auto' }))
const size = Buffer.alloc(4)
size.writeUInt32BE(header.length)
await send.writeAll(Buffer.concat([size, header, Buffer.alloc(32000)]))
if (when === 'after') {
  await send.finish()
  await send.stopped()
} else await new Promise((done) => setTimeout(done, 500))
process.send('sent')
setInterval(() => {}, 1000)
