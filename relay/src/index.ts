// An iroh relay for the devices of one person, on the free plan of Cloudflare Workers.
// It passes on packets that iroh already encrypted. It cannot read them.
//
// crypto.ts, framing.ts and handshake.ts are copied from github.com/thibmeu/iroh-relay (MIT, see LICENSE-iroh-relay).
// Different from that project: one object for all devices, and the object can sleep while the devices are quiet.
import { DurableObject } from "cloudflare:workers";
import { randomChallenge, verifyChallengeSignature } from "./crypto.js";
import {
	decodeClientToRelay,
	encodeRelayToClient,
	forwardDatagramFrame,
	Status,
} from "./framing.js";
import {
	decodeClientAuth,
	encodeServerChallenge,
	encodeServerConfirmsAuth,
	encodeServerDeniesAuth,
} from "./handshake.js";

interface Env {
	RELAY: DurableObjectNamespace<Relay>;
	/** IDs of the devices that may use this relay, with commas. Empty = nobody. */
	DEVICES: string;
}

/** Saved with each connection, so it is still there after the object slept. */
type State = { challenge: Uint8Array; opened: number } | { id: string; since: number };

const PROTOCOL = "iroh-relay-v2";
const LOGIN_MS = 10_000;

const hex = (bytes: Uint8Array) => bytes.toHex();
const state = (ws: WebSocket) => ws.deserializeAttachment() as State;

export default {
	fetch(request, env) {
		const { pathname } = new URL(request.url);
		// iroh measures the time to the relay with this address.
		if (pathname === "/ping") return new Response(null, { headers: { "access-control-allow-origin": "*" } });
		if (pathname !== "/relay") return new Response(null, { status: 404 });
		const offered = request.headers.get("sec-websocket-protocol")?.split(",").map((name) => name.trim());
		if (request.headers.get("upgrade")?.toLowerCase() !== "websocket" || !offered?.includes(PROTOCOL))
			return new Response(null, { status: 426 });
		return env.RELAY.getByName("relay").fetch(request);
	},
} satisfies ExportedHandler<Env>;

export class Relay extends DurableObject<Env> {
	fetch(): Response {
		for (const ws of this.ctx.getWebSockets()) {
			const old = state(ws);
			if ("opened" in old && Date.now() - old.opened > LOGIN_MS) ws.close(1008, "no login");
		}
		const { 0: client, 1: server } = new WebSocketPair();
		const challenge = randomChallenge();
		// Not server.accept(): only this way the object can sleep.
		this.ctx.acceptWebSocket(server);
		server.serializeAttachment({ challenge, opened: Date.now() } satisfies State);
		server.send(encodeServerChallenge(challenge));
		return new Response(null, {
			status: 101,
			webSocket: client,
			headers: { "sec-websocket-protocol": PROTOCOL },
		});
	}

	async webSocketMessage(ws: WebSocket, message: ArrayBuffer | string): Promise<void> {
		try {
			if (typeof message === "string") throw new Error("text");
			const bytes = new Uint8Array(message);
			const from = state(ws);
			if (!("id" in from)) return await this.login(ws, from.challenge, bytes);
			// A connection can stay open when the list changes. So check the list again.
			if (!this.allowed(from.id)) return ws.close(1008, "not authorized");
			const frame = decodeClientToRelay(bytes);
			if (frame.type === "ping") ws.send(encodeRelayToClient({ type: "pong", data: frame.data }));
			if (frame.type === "datagrams") {
				const to = this.find(hex(frame.dstEndpointId));
				to?.send(forwardDatagramFrame(bytes, Uint8Array.fromHex(from.id)));
			}
		} catch {
			ws.close(1002, "protocol error");
		}
	}

	webSocketClose(ws: WebSocket): void {
		const gone = state(ws);
		if (!("id" in gone) || this.find(gone.id)) return;
		const frame = encodeRelayToClient({ type: "endpointGone", endpointId: Uint8Array.fromHex(gone.id) });
		for (const { ws: other } of this.devices()) other.send(frame);
	}

	private async login(ws: WebSocket, challenge: Uint8Array, bytes: Uint8Array): Promise<void> {
		const { publicKey, signature } = decodeClientAuth(bytes);
		const id = hex(publicKey);
		if (!this.allowed(id) || !(await verifyChallengeSignature(publicKey, signature, challenge))) {
			ws.send(encodeServerDeniesAuth("not authorized"));
			return ws.close(1008, "not authorized");
		}
		// A device that lost its network connects again. The newest connection gets the packets.
		// The old one stays open: two programs with one key would throw each other out without end.
		this.find(id)?.send(encodeRelayToClient({ type: "status", status: Status.SameEndpointIdConnected }));
		ws.serializeAttachment({ id, since: Date.now() } satisfies State);
		ws.send(encodeServerConfirmsAuth());
	}

	private allowed(id: string): boolean {
		return this.env.DEVICES.split(",").some((device) => device.trim() === id);
	}

	private devices() {
		return this.ctx.getWebSockets().flatMap((ws) => {
			const device = state(ws);
			return ws.readyState === WebSocket.OPEN && "id" in device && this.allowed(device.id) ? [{ ws, ...device }] : [];
		});
	}

	/** The newest connection of a device. */
	private find(id: string): WebSocket | undefined {
		return this.devices().filter((device) => device.id === id).sort((a, b) => b.since - a.since)[0]?.ws;
	}
}
