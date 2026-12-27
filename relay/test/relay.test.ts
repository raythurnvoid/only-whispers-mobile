import { env, runInDurableObject, SELF } from "cloudflare:test";
import { beforeEach, expect, it } from "vitest";
import { deriveChallengeKey } from "../src/crypto.js";
import { decodeRelayToClient, encodeClientToRelay, FrameType, Status } from "../src/framing.js";
import { encodeClientAuth } from "../src/handshake.js";

const hex = (bytes: Uint8Array) => bytes.toHex();

async function newKey() {
	const pair = (await crypto.subtle.generateKey("Ed25519", true, ["sign", "verify"])) as CryptoKeyPair;
	const id = new Uint8Array((await crypto.subtle.exportKey("raw", pair.publicKey)) as ArrayBuffer);
	return { id, privateKey: pair.privateKey };
}
type Key = Awaited<ReturnType<typeof newKey>>;

/** Changes the list in the running relay, like a new list on Cloudflare. */
const allow = (...keys: Key[]) =>
	runInDurableObject(env.RELAY.getByName("relay"), (relay: any) => {
		relay.env = { ...relay.env, DEVICES: keys.map((key) => hex(key.id)).join(",") };
	});

/** Connects and logs in. `signer` is another key for a wrong signature. */
async function connect(key: Key, signer = key) {
	const response = await SELF.fetch("https://relay.test/relay", {
		headers: { Upgrade: "websocket", "Sec-WebSocket-Protocol": "iroh-relay-v2" },
	});
	const ws = response.webSocket!;
	ws.binaryType = "arraybuffer";
	const messages: Uint8Array[] = [];
	let wake = () => {};
	let closed: number | undefined;
	ws.addEventListener("message", (event) => { messages.push(new Uint8Array(event.data as ArrayBuffer)); wake(); });
	ws.addEventListener("close", (event) => { closed = event.code; wake(); });
	ws.accept();
	const next = async () => {
		while (!messages.length) {
			if (closed) throw new Error(`closed ${closed}`);
			await new Promise<void>((resolve) => { wake = resolve; });
		}
		return messages.shift()!;
	};
	const challenge = (await next()).slice(1);
	const signature = await crypto.subtle.sign("Ed25519", signer.privateKey, deriveChallengeKey(challenge));
	ws.send(encodeClientAuth(key.id, new Uint8Array(signature)));
	return { ws, next, login: (await next())[0] };
}

const packet = (to: Key, text: string) =>
	encodeClientToRelay({ type: "datagrams", dstEndpointId: to.id, datagrams: { ecn: 0, contents: new TextEncoder().encode(text) } });

async function text(next: () => Promise<Uint8Array>) {
	const frame = decodeRelayToClient(await next());
	if (frame.type !== "datagrams") throw new Error(frame.type);
	return `${hex(frame.remoteEndpointId)} ${new TextDecoder().decode(frame.datagrams.contents)}`;
}

let laptop: Key, phone: Key, stranger: Key;
beforeEach(async () => {
	[laptop, phone, stranger] = [await newKey(), await newKey(), await newKey()];
	await allow(laptop, phone);
});

it("passes a packet between two devices of the list", async () => {
	const [a, b] = [await connect(laptop), await connect(phone)];
	expect([a.login, b.login]).toEqual([FrameType.ServerConfirmsAuth, FrameType.ServerConfirmsAuth]);
	b.ws.send(packet(laptop, "hello"));
	expect(await text(a.next)).toBe(`${hex(phone.id)} hello`);
});

it("refuses a device that is not on the list", async () => {
	const { login, next } = await connect(stranger);
	expect(login).toBe(FrameType.ServerDeniesAuth);
	await expect(next()).rejects.toThrow("closed 1008");
});

it("accepts spaces in the list, because the user can edit it by hand", async () => {
	await runInDurableObject(env.RELAY.getByName("relay"), (relay: any) => {
		relay.env = { ...relay.env, DEVICES: `${hex(laptop.id)} , ${hex(phone.id)}\n` };
	});
	expect((await connect(laptop)).login).toBe(FrameType.ServerConfirmsAuth);
	expect((await connect(phone)).login).toBe(FrameType.ServerConfirmsAuth);
	expect((await connect(stranger)).login).toBe(FrameType.ServerDeniesAuth);
});

it("refuses everybody when the list is empty", async () => {
	await allow();
	expect((await connect(phone)).login).toBe(FrameType.ServerDeniesAuth);
});

it("refuses the ID of a known device without its key", async () => {
	expect((await connect(phone, stranger)).login).toBe(FrameType.ServerDeniesAuth);
});

it("does not pass on a packet before the login", async () => {
	const a = await connect(laptop);
	const response = await SELF.fetch("https://relay.test/relay", {
		headers: { Upgrade: "websocket", "Sec-WebSocket-Protocol": "iroh-relay-v2" },
	});
	const ws = response.webSocket!;
	const closed = new Promise<number>((resolve) => ws.addEventListener("close", (event) => resolve(event.code)));
	ws.accept();
	ws.send(packet(laptop, "no login"));
	expect(await closed).toBe(1002);
	const b = await connect(phone);
	b.ws.send(packet(laptop, "after"));
	expect(await text(a.next)).toBe(`${hex(phone.id)} after`);
});

it("cuts off a connected device that was removed from the list", async () => {
	const [a, b] = [await connect(laptop), await connect(phone)];
	await allow(laptop);
	b.ws.send(packet(laptop, "still here"));
	await expect(b.next()).rejects.toThrow("closed 1008");
	// And it gets nothing any more.
	a.ws.send(packet(phone, "secret"));
	await expect(b.next()).rejects.toThrow("closed 1008");
});

it("keeps the old connection open when the same device connects again, the newest gets the packets", async () => {
	const a = await connect(laptop);
	const old = await connect(phone);
	await new Promise((resolve) => setTimeout(resolve, 5));
	const newest = await connect(phone);
	expect(decodeRelayToClient(await old.next())).toEqual({ type: "status", status: Status.SameEndpointIdConnected });
	a.ws.send(packet(phone, "one"));
	expect(await text(newest.next)).toBe(`${hex(laptop.id)} one`);
	old.ws.send(encodeClientToRelay({ type: "ping", data: new Uint8Array(8) }));
	expect(decodeRelayToClient(await old.next()).type).toBe("pong");
	newest.ws.close();
	await new Promise((resolve) => setTimeout(resolve, 20));
	a.ws.send(packet(phone, "two"));
	expect(await text(old.next)).toBe(`${hex(laptop.id)} two`);
});
