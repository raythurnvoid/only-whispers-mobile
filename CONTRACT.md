# Contract between the phone and the laptop, version 1

For the builder of the laptop part in Only Whispers. Both sides use iroh-ffi 2.0.0 (`@number0/iroh` 2.0.0 on the laptop). The phone is always the one that connects. `laptop-test/receiver.mjs` is a small working example of the laptop side. Copy its behavior.

## Two places, no setting

| Place | Path | Relay |
|---|---|---|
| Home: the laptop uses the hotspot of the phone | direct | not used |
| Office Wi-Fi or Ethernet and phone on mobile data | Tailscale on both devices | no app relay |

Pair nearby once. Prefer the selected computer over its alternatives. A lost answer never triggers a second action.

The app relay setting stays empty. Tailscale handles its own connections. On Windows, the final encrypted pairing reply, library hello and successful keyboard reply may include `tailscale`, a numeric IPv4 address and the receiver port. Keep it with the same encrypted ticket. An older peer can omit or ignore this field. Do not put it in a search, QR code or log. Connect nearby again after a change of address or port.

The phone requires an active VPN with its own address in the shared range and a matching route. Windows checks the actual destination against the current Tailscale adapter and the sender against the shared range. Both ends still check the paired keys. No search or pairing over Tailscale. If Windows lacks a nearby rule, the receiver may bind only to that adapter with its own active rule and an existing pair. An explicit block wins.

The open computer list tests each computer. A test sends `{"v":1,"op":"routeInfo"}` and never audio. Five seconds after a failed test the next one starts, until the computer answers. The tests stop during a dictation and when the user leaves the list. They never change the chosen computer or the order. The receiver reports the route of the initial packet and the current Tailscale endpoint when available. This says nothing about a later path change within iroh. A busy computer or a legacy peer that rejects this request is connected, without a route. A computer that no longer knows the phone is not tested again.

Never use n0's relays or n0's address service: use `presetMinimal`, and only the relay from the settings.

## What the laptop must do

1. **Key.** One iroh secret key for each laptop, made once, saved with Electron's `safeStorage`. Never copy it to another laptop.
2. **Port for iroh.** UDP 42158 on all IPv4 networks. If it is busy, try 42160, then 42161 and so on up to 42167, and take the first free one. If all are busy, log `failed` and tell the user that the phone cannot connect. Try 42158 first at each start.
3. **Answer searches.** Listen on UDP 42159. For the message `only-whispers/find/1 <own ID>` send `only-whispers/here/1 <own ID> <iroh port>` back to the sender, for example `only-whispers/here/1 42ce… 42158`. Stay silent for every other message. The only exception is the open search while "Pair a phone" is open (see Pairing nearby). If port 42159 is busy, log `search_port_busy` and go on without it. Then the phone has only the addresses from the pairing, and they get old when the hotspot restarts.
4. **Relay.** Its address is a setting, for example `https://only-whispers-relay.<name>.workers.dev`. Empty = no relay. Empty in the first version.
   - The log must say if the relay accepted the laptop: `endpoint.homeRelayStatus()` has `isConnected` and `authDeniedReason`. Refused = the laptop is not on the list of the relay.
   - **Optional, not needed for the first version:** leave the relay at home. It saves only about 2 % of the free limits, but then Cloudflare does not see the laptop at home. When a paired phone connects directly, compare its address (`connection.paths()`, the selected path) with the default gateway of the laptop (PowerShell: `(Get-NetRoute -DestinationPrefix '0.0.0.0/0').NextHop`). Same address = the laptop is on the phone's hotspot: `endpoint.removeRelay(url)`. Look at `os.networkInterfaces()` every 10 seconds. When the IPv4 addresses change: `endpoint.insertRelay({ url })`. Leaving and coming back is tested (the connection to the relay closes about one minute after `removeRelay`). This rule is not tested.
5. **Windows Firewall.** Without a rule the home path does not work. The relay needs no rule.

   **A rule fits** when it is active, inbound, "Allow", for exactly this program, for UDP with the ports 42158 to 42167 (or all ports), for the local network (or all addresses), and for the type (Private or Public) of every network that the laptop is in now. A network without room for a second device, like Tailscale, does not count. It does not matter who made the rule. So the rule that Windows makes after its own question is also good.

   A rule of somebody else with any limit on ports or addresses may count as "does not fit", even if it is enough. Then the user sees "Allow", and one click ends it. A wrong "fits" is worse: the phone says "No answer", and nobody sees why.

   | Rules for this program | Ports 42158 to 42167 | What the user sees |
   |---|---|---|
   | An active "Block" rule for UDP, inbound | closed | Windows blocks the phone. "Block" wins over every "Allow" |
   | No rule fits | closed | a button "Allow" |
   | A rule fits | open | nothing |

   **First the rule, then the ports.** If the ports open before, Windows asks by itself, and "Cancel" there makes a "Block" rule.

   **Look again while the app runs**, also after sleep and after a change of the network. Windows can change the type of the hotspot: on 2026-12-24 it was "Private" in the morning and "Public" in the afternoon. No rule fits any more: close the ports. A rule fits again: open them. This may take up to 15 seconds.

   **Only the user changes rules**, with a click on "Allow" and then "Yes" in the question of Windows. The app never adds, changes or deletes a rule by itself. "Allow" makes this rule:

   ```powershell
   New-NetFirewallRule -DisplayName 'Only Whispers phone' -Direction Inbound -Action Allow -Profile Private,Public -Protocol UDP -LocalPort 42158-42167 -RemoteAddress LocalSubnet -Program '<folder of Only Whispers>\only-whispers.exe'
   ```

   `LocalSubnet` lets in only devices of the same network. In a public Wi-Fi these can be strangers, so the laptop must refuse every phone that is not on its list.

   Company networks (the type "Domain") are not in the first version.
6. **Packing.** `electron-builder.json` needs `asarUnpack` for `**/node_modules/@number0/iroh*/**/*`.

## Which laptop, and how long

**Inference** combines first use, pairing, computer order and the optional model download. Home is at the top left. Android Back returns to Maranza when its Edit action opened the page.

**Automatic** is the default for keyboard dictation. **This phone** saves a local-only choice for Maranza, the Only Whispers keyboard and new Home recordings. Read it once per take. Even if the model fails or is removed, never send that take to a computer or Google. Keep the computer selected for the library and the order for Automatic.

An explicit choice in Home or the keyboard sets both and puts that computer first. Existing pairings start with that selection for both. The keyboard remembers a separate current computer in the encrypted list. When it stops answering, remember the first verified alternative. Do not switch on a pending check or a refusal. Do not move back when the former computer returns. An automatic change leaves Home, the list order and ongoing work alone. Adding a laptop keeps the current choice.

In Maranza, a saved order overrides the keyboard choice for future dictations only. Try verified computers in that order. Keep the order when a computer goes offline. New computers go last. Home and the separate voice keyboard keep their own choices. The user drags the computers into order in the computer list. A screen reader has the actions **Move up** and **Move down** there. The action `com.raythurnvoid.onlywhispers.COMPUTERS` opens that list, since version 0.6.0. Only the signed keyboard can read display names and send back a new order by position. Reject an outdated list. No pairing details leave Only Whispers.

**Keyboard in Automatic mode.** Search before opening the microphone. A nearby answer is an address hint. Check the computers concurrently on one phone endpoint. Try a nearby hint separately, then give iroh the saved direct addresses and any eligible VPN address in one dial. The saved dial has 3 seconds, or 8 seconds with VPN or relay. A stale nearby hint can add a separate 3-second attempt.

**Background checks.** Start the foreground service from the visible app with a paired computer, or when a keyboard is used. It needs neither the Only Whispers keyboard nor the microphone permission. No boot or automatic restart after Stop. Check on unlock and network or pairing changes. Check again 30 seconds after each answer. Limit a check to 12 seconds. Pause while locked, screen off or offline. Drop the old endpoint and answers when the network or paired routes change. The service never opens the microphone.

On a tap, try the current computer among verified answers up to 45 seconds old. Use the first verified alternative without waiting for a pending check. Allow up to 3 seconds total for service startup, pending answers and new dials, or 2 seconds when the speech model on the phone is ready. If Android refuses to start the service, check directly at once. If startup is still pending at the deadline, offer a retry without opening the microphone. Limit a dial to 1 second when another computer can still be tried. A failed dial needs a full check before changing the saved computer. These limits end before speech. During computer dictation, only check other computers while the list is open. A choice or service change never moves a recording.

Each probe sends only `libraryInfo` on the dictation protocol. A v1 reply or an old desktop's explicit `failed` reply confirms a paired receiver, without testing the speech model. Refusal and busy are errors. Close the probe. Each connection allows only one stream. Open a new connection for the winner on the same endpoint. Only start recording after opening the stream and writing its header. A lost connection before recording can move to another checked computer. Never resend sound or repeat a submitted take.

The keyboard opens a native popup. List ready computers first, current first within that group. Checking, unavailable and disconnected entries are disabled. Opening it before recording cancels the take but leaves background checks running. Choosing or closing it checks again. During recording, changing the destination requires confirming discard and speaking again. Stop ends capture and closes the choice.

**Speech model in Automatic mode.** It is an optional download. When it is installed and passed its speed test, it comes after the computer and before Google, in both keyboards. The phone keeps the sound of a take in memory until its text is there. The computer still gets the sound live.

| What happens | What the phone does |
|---|---|
| No computer is ready in time, or it refuses before the recording. The time is 2 seconds with background checks. Any search ends after 5 seconds, also a direct one with a relay, or when a computer connects but does not take the sound | records for its own model. A computer that answers later gets no sound |
| The connection is lost, or the computer answers `busy` or `failed`, after the recording started | lets the user speak on, then writes the text of the whole take itself |
| No answer 10 seconds after Stop, plus one tenth of the length of the take | closes the connection without `cancelled` and writes the text itself. The computer can still finish its text and keep it in its history |
| `no_speech` | ends dictation without writing or asking to retry |

After `onListen`, `onText("")` means silence, including an empty phone result unless a recording or connection failed. Before `onListen`, the same reply means This phone could not start. Show a message and offer Edit. The service also shows a message for keyboards that close on empty text.

**Compatibility.** Install and verify Maranza from `8cc5955a7` or later before updating Only Whispers. Earlier keyboards can erase selected text when they receive an empty reply. Both carry version 4.4.6 code 4460, so check the signed APK and source revision. Recheck this requirement before a public release. Never use an early `onProblem` for this case because Maranza may start Google.

Without the model, a computer that fails after the recording started ends the take with a message, see "Cancel and lost connections". The phone never sends a take again and never uses two texts for one take.

In Automatic mode, when neither a computer nor the model is ready before recording, Maranza and the Only Whispers keyboard can each check Google speech. Older versions of Maranza can open the Only Whispers keyboard, which skips the second search for 3 seconds. A supported Google on-device service owns its microphone. Regular Google speech may send audio online. Keep earlier grants and ask for consent before its first use without a grant. Cancel grants nothing. When Google ends with only a part of the text, the keyboard writes that part once and says so. After Maranza opened it, it goes back after 4 seconds. No speech or result from Google goes to a computer or Home.

**Home and single-computer operations.** These use separate route attempts.

| Step | What the phone does | Longest time |
|---|---|---|
| 1. Search | Asks its network for all paired laptops, 4 times, every 250 ms. If the first one of the list answers, it goes on at once. If only another one answers, it waits the full second for the first one. | 1 s |
| 2. Direct | Try this computer's nearby answer if present. | 3 s |
| 3. Saved | Try its saved addresses and any configured relay. | 8 s with a relay, 3 s without |
| 4. Tailscale | Try its eligible saved VPN address with the same laptop key and no app relay. | 8 s |

Repeat steps 2 to 4 for the next computer on a fresh Home open. If discovery ended early and missed it, search again for the remaining computers. Skip unavailable routes. With a silent first computer, saved direct and eligible VPN, the nearby second computer gets its turn after up to 1 + 3 + 8 seconds of network waits.

**No laptop answers the explicit connection test.** The phone shows:

> Open Only Whispers on your computer

**A paired laptop answers the search, but not the connection.** iroh can lose its port on the laptop after a change of the network. Then the phone shows:

> Couldn’t connect to <name>

It does not show this after a refusal, a Cancel or a lost connection. It also does not show it while pairing: a QR code has no name yet, and the name from the open search comes from a stranger. There it says "No answer from your computer".

| Case without a VPN route | Search and connection waits |
|---|---|
| Laptop asleep or off, or Only Whispers closed, no relay | 4 s for one connection search |
| The same with a relay | 9 s for one connection search |
| One laptop answers the search, but not the connection, no relay | 6 to 7 s |

When the connection is lost later, the phone shows other texts, see "Cancel and lost connections". Call `endpoint.close()` when Only Whispers closes. Then the phone sees it at once, not after 30 to 35 s.

## Who may connect

- The public half of a key is the ID of a device. iroh proves at the start of each connection that the other side holds the key.
- The laptop keeps a list of paired phone IDs. For any other ID it closes the connection at once with code 403 and reason `unknown device`. It reads nothing before this check. The check is the same for direct and relay. The only exceptions are the two pairing protocols (see Pairing and Pairing nearby).
- **Only the own networks.** The laptop answers searches (both kinds) and takes direct connections only when the address of the sender is in one of its own IPv4 networks: Wi-Fi, a USB cable to the phone, a network cable. **A VPN tunnel is not an own network.** In `os.networkInterfaces()` most tunnels (Tailscale, NordVPN, OpenVPN) have the MAC address `00:00:00:00:00:00`. Some company VPNs have a normal one. The laptop cannot see that they are a VPN, so they count as an own network. The phone does the same: it searches only in networks with a broadcast address, and a VPN and mobile data have none. A firewall rule can be for all addresses, so the rule alone is not enough. This is only for direct connections. A connection through our own relay is a different case. We look at it again when the relay comes.
- **This rule is only for the start of a connection.** After the first packet iroh itself tells the other device all addresses of the laptop, also the one of a VPN. Also a device that is refused at once learns them. An open connection can move to another path. iroh-ffi 2.0.0 has no switch for this. The data stays encrypted, and only a paired phone can dictate.
- **A VPN on the phone that takes all traffic hides the laptop.** Android sends the search into the VPN then, and the phone says "No answer". Known limit. The VPN must allow devices of the local network.
- **Limits for unknown devices,** so that a stranger cannot fill the memory or the time of the laptop: at most 20 connections at the same time that are not from a paired phone, at most 3 from one address, 5 seconds for the start of a connection, one stream. For a search look at its text first, and only then at the networks. Keep the list of the networks for 1 second, because Windows needs long to make it. The example does not have these limits.
- **Limits for a paired phone,** so that a broken phone cannot fill the memory either:
  - At most 10 open connections for each phone. The laptop closes the 11th with the reason `too many`.
  - At most 2 dictations of one phone at the same time. The third one gets the answer `busy`, after its sound. A lost dictation counts too, until the laptop sees it. **Known limit:** a phone that loses two dictations within about 30 seconds gets `busy` for 31 to 33 seconds.
  - One stream for each connection. A second one, two-way or one-way, closes the connection with the reason `one stream`.
  - Both come with code 1. Other ends have code 1 too (`late`, `failed`), so the phone reads the reason, never the code.
  - The app needs one connection with one stream for each dictation, test and pairing, and closes it at the end. Each computer gets only one connection test at a time. A lost connection counts until the laptop sees it (30 to 35 s).
- When the user removes a phone from the list, close its open connections at once (`closeRemovedPhones()` in the example). Check the list again at each dictation.
- The phone connects only to the ID of its paired laptop. The answer to a search is only an address to try: every device in the same Wi-Fi can answer. iroh checks the key of the laptop there. So a device in the same Wi-Fi can stop the connection with a wrong answer, but it cannot hear the sound.
- The relay has its own list with the IDs of all phones and laptops. It refuses all others. The relay cannot read the sound or the text. The list on the relay does **not** replace the list on the laptop.

## One dictation

Protocol name (ALPN): `only-whispers/dictation/1`. One connection and one two-way stream for each dictation.

**Phone to laptop**

1. 4 bytes: size of the header, big-endian. At most 4,096.
2. The header, JSON in UTF-8:

   ```json
   {"v": 1, "audio": "pcm_s16le", "rate": 16000, "channels": 1, "language": "auto"}
   ```

3. The sound, raw, while the user speaks. 32,000 bytes per second.
   The laptop puts small parts together up to 0.1 s (3,200 bytes) before it uses them. At the end of the stream it uses the rest too. The phone sends parts of 0.1 s.
4. End of the stream = the user tapped Stop.

At most 10 minutes of sound.

**Laptop to phone**

One JSON text in UTF-8, then the end of the stream:

```json
{"text": "hello test", "language": "en"}
```

or

```json
{"error": "no_speech"}
```

| Error | When |
|---|---|
| `no_speech` | no words in the sound |
| `too_long` | more than 10 minutes of sound (19,200,000 bytes) |
| `busy` | the laptop cannot take it now, for example a third dictation of the same phone |
| `failed` | everything else: header too big, no JSON, a `v`, `audio`, `rate` or `channels` that you do not know, a problem while writing the text |

**The phone does not trust the text.** It removes all control characters except the line break, and the signs that turn the direction of the text around. In a field without a class (a terminal) it changes line breaks into spaces, because there a line break is the Enter key and would run the line as a command.

**Where the sound goes.** The phone sends it only to the laptop. The speech model on the phone sends it nowhere. When the user chose an online service in Only Whispers (for example Mistral), the laptop sends the sound or the text there. The page "Phone" on the laptop must say this.

Always send an answer, also for a message that you cannot use. If not, the phone waits. The single answer is at most 1,000,000 bytes. Only an app recording can ask for parts as described below.

**Read the sound to its end before you answer, also for an error** (`busy`, `too_long`, `failed`). The phone reads the answer only after Stop. If the laptop stops reading, the phone cannot send any more after about 39 seconds of sound, and it waits without end. Tested. You can throw the sound away while you read it.

The phone waits 120 seconds for the answer. With its own speech model it waits only 10 seconds plus one tenth of the length of the take. Speech to text and cleanup together must be faster. If the cleanup is too slow, send the text without cleanup.

### Cancel and lost connections

| When | What the laptop sees | What the laptop does |
|---|---|---|
| Before Stop: Cancel, or the connection is lost | reading the sound fails (reset, or the connection ended) | throws the sound away |
| After Stop: Cancel | `connection.closeReason()` contains `cancelled` (the phone closed with code 1 and this reason) | throws the sound and the text away |
| After Stop, and the laptop has all the sound: connection lost, or the user left the app without Cancel | any other close reason, or nothing yet | finishes the text and keeps it in its history |

Do it in this order, as in `dictation()` in `laptop-test/receiver.mjs`:

1. Read the sound to the end of the stream. From here on the work does not stop when the connection is lost.
2. The text is ready. If `closeReason()` contains `cancelled`: throw everything away, done.
3. Save the text in the history, before you send it. Wait until it is saved. If saving fails, send the text anyway.
4. Send the answer, `finish()`, then wait for `send.stopped()`. `null` = the phone has the whole answer.
5. When the phone has the whole answer, wait for `connection.closed()`. The phone closes the connection right after the answer. Without this wait, a Cancel at this moment comes too late.
6. If `closeReason()` contains `cancelled` now, delete the text from the history again.

If the laptop cannot tell, it keeps the text. A Cancel can also get lost: when the network is gone, the laptop never hears it. Then one extra text is in the history.

Why a close code: after Stop the phone cannot reset its stream any more (iroh answers `ClosedStream`). Its signal "I read no more" gets lost when the connection closes right after it. Both tested. The phone uses one connection for each dictation, so the code is clear.

**What the phone shows.** After Stop it knows from iroh if the laptop got all the sound (`send.stopped()` is `null`, also after the connection is lost). With a ready speech model, the phone writes the text itself instead of showing one of the connection, `busy` or `failed` errors below.

| Case | Text on the phone | Comes after |
|---|---|---|
| Connection lost before Stop | "Connection lost" and the button **Say it again** | 30 to 35 s, or at once when Only Whispers closes |
| The laptop closes with `too many`, before or after Stop | "The computer is busy". The recording stops | at once |
| The answer is `busy` | "The computer is busy". The words are gone, the user must say them again | after Stop, not before |
| The laptop closes before Stop with another reason (`one stream`, `late`, `failed`) | "Connection lost" and the button **Say it again**. The recording stops | at once |
| Connection lost, the laptop has all the sound | "Your text is on <name>" | 30 to 35 s |
| Connection lost, not sure. Also when Only Whispers closes | "Check <name> for your text" | 30 to 35 s, or at once when Only Whispers closes |
| The laptop closes after Stop with another reason (`one stream`, `late`, `failed`) | the same text: "Check <name> for your text" | at once |
| The text is there, but no field has the focus any more (some apps take it away when the keyboard changes) | "Tap the field to add your text" | at once |
| Our keyboard ended while it was open (a crash, an update, a restart of the phone), and Android opened it again | "Check <name> for your text" when a computer had the take, else "The keyboard stopped". It does not record then, because nobody tapped the microphone | at the next tap on a field |
| Connection fine, but no answer | "Check <name> for your text" | 120 s |

## Rules

- `language` is `auto`, `en` or `it`. The laptop finds the language itself for `auto`.
- Never write sound, text, keys, IDs, addresses (also not the one of the relay) or error messages to a log. Allowed: time, `connected` / `answered` / `kept` (only in the history, the phone did not get it) / `cancelled` / `failed` / `refused`, `direct` or `relay` with the round trip time, number of sound bytes, time needed, relay `off` / `connected` / `refused` / `no_connection`, `search_port_busy`, `paired` / `pairing_refused` / `pairing_unsure` (without the name). Never the 6 digits.
- New header fields are allowed. The laptop ignores fields it does not know. A change that breaks old phones needs a new protocol name.

## Pairing

Protocol name (ALPN): `only-whispers/pair/1`. `laptop-test/` is a working example.

**On the laptop.** The user opens "Pair a phone". The laptop makes a code and shows a QR code with this text:

```
onlywhispers://pair#<iroh ticket>.<code>
```

- The ticket is `EndpointTicket.fromAddr(new EndpointAddr(id, relay, addresses)).toString()`: the ID of the laptop, the address of the relay (none in the first version) and the addresses of the laptop in all its own networks (see above) with the real port. With the hotspot and a USB cable at the same time, these are two. It has no dot and no secret.
- The code is 16 random bytes as 32 small hex letters. It works once and for 5 minutes. Keep it only in memory. Only one code is valid: a new QR code makes the old one invalid. Closing the page makes it invalid too.

**On the phone.** The user scans the QR code in the app. The phone connects to the laptop (the three steps above). iroh proves that it is the laptop from the QR code. Only then the phone opens one two-way stream and sends 4 bytes with the size (big-endian, at most 4,096), then this JSON in UTF-8, then the end of the stream:

```json
{"code": "0f3a…", "name": "Pixel 8"}
```

**The laptop checks, in this order:**

1. No valid code now: read nothing and refuse.
2. The message does not come within 10 seconds, is too big or is no JSON: refuse.
3. The code is not the valid one, or it got too old: refuse. A wrong code does not use up the right one.
4. The code is right: make it invalid at once, save the phone, then answer `{"name": "<name of the laptop>"}` and end the stream. The phone closes the connection.

Refuse = close the connection with code 403 and reason `code not valid`. It is the same for a wrong, an old and a used code. Ask for a new code. Somebody in the same network who has a photo of the QR code can be faster than the user.

If the connection breaks before the phone has the answer, the laptop has the phone in its list, but the phone does not have the laptop. The user makes a new QR code and scans again.

### Pairing nearby

A second way, without the camera. The QR code stays. Protocol name (ALPN): `only-whispers/pair-near/1`. An old phone or laptop does not know it and works as before.

The phone lists the laptops in its network, the user taps one, both screens show the same 6 digits, and the user taps "Codes match" on both. The digits are needed because every device in the network can answer the search and say that it is the laptop.

**When it is on.** Exactly while a QR code is valid: "Pair a phone" is open and its 5 minutes are not over. It ends when a phone was paired, in any of the two ways, and when the user closes the page. Both also end a comparison that is open. Only when the 5 minutes are over, a comparison that has started may finish.

**1. Open search.** The phone sends `only-whispers/find-new/1` to UDP 42159 of its own networks, once per second while the list is on the screen. The laptop answers the sender, only while pairing nearby is on:

```
only-whispers/here-new/1 <own ID> <iroh port> <name>
```

The name is the rest of the message, in UTF-8, cut and cleaned as below. The phone cuts and cleans it again, and shows at most 10 laptops. The answer is only a hint.

**2. The messages.** The phone connects to the ID and the address from the answer, never through a relay, and opens one two-way stream. It tries once, for at most 8 seconds, because with weak Wi-Fi the first packets can get lost. Each message is 4 bytes with the size (big-endian, at most 4,096), then JSON in UTF-8.

| | From | Message | Meaning |
|---|---|---|---|
| 1 | phone | `{"commit": "<64 hex letters>"}` | SHA-256 of the text of its random number. So it cannot change the number later |
| 2 | laptop | `{"random": "<32 hex letters>"}` | 16 new random bytes |
| 3 | phone | `{"random": "<32 hex letters>"}` | its 16 new random bytes. The laptop checks them against message 1 |
| | both | | **show the 6 digits** |
| 4 | phone | `{"name": "Pixel 8"}` | the user tapped "Codes match" on the phone |
| 5 | laptop | `{"name": "<name>", "ticket": "<iroh ticket>"}` | the user tapped "Codes match" on the laptop, and message 4 is there. The ticket is the one of the QR code |

- All hex letters are small. Refuse a number with another length or other letters.
- The order of 1, 2 and 3 is the protection. Nobody can choose a number after seeing the one of the other side, so nobody can try until the digits are equal. The laptop never sends message 2 before it has message 1. The phone never sends message 3 before it has message 2.
- The phone sends its name only in message 4. The laptop shows it only after the click of its own user. Before that it always shows "A phone wants to pair", also when message 4 is there already. A stranger can send any name at once, and it must not help them.

**3. The digits.** SHA-256 of this text, with one space between the parts:

```
only-whispers/pair-near/1 <ID of the phone> <ID of the laptop> <random of the phone> <random of the laptop>
```

The first 4 bytes as a number (big-endian), modulo 1,000,000, with zeros in front up to 6 digits. Each side takes the ID of the other from the connection (`remoteId()`), never from a message or from the search. Example for the tests of both sides:

| Part | Value |
|---|---|
| ID of the phone | `1f` 32 times |
| ID of the laptop | `2e` 32 times |
| Random of the phone | `a481bfbf4b0640f280161404f64f4a03` |
| Random of the laptop | `00112233445566778899aabbccddeeff` |
| Commit | `303768504126eb3d1c6d3c6b9ccd07395ed5ebd69115a4528f887afee42551a8` |
| Digits | `066487`, on the screen `066 487` |

**4. The end.** Each side saves nothing before its own user confirmed and the other side confirmed too. But the other side can be a stranger in the middle, and a stranger confirms at once. So when the user taps "Codes match" on one side before they compare, this side can save the stranger. "They don't match" on the other side cannot take this back. So "saved nothing" is true only for the side that shows it, and the texts say this.

1. The laptop has message 4 and the click of its user. It saves the phone, then sends message 5. If it cannot save, it refuses and does not send message 5.
2. The phone checks that the ID in the ticket is the ID of the connection, saves the laptop, then closes the connection with code 0 and reason `paired`.
   If the ID is wrong or the phone cannot save, it closes with code 1 and reason `cancelled`. When it cannot save, it says: "Couldn’t save. Check phone storage".
3. The laptop sees `paired` in `closeReason()`: the phone is in the list on the page. It sees `cancelled`: the phone saved nothing, so the laptop takes back only the entry of this phone. An older entry of this phone comes back. All other phones stay as they are now, because the user can remove one in the meantime.

"They don't match" on the laptop also counts after "Codes match", until the laptop has `paired`: it closes the connection (see Refuse) and takes back the entry of this phone. The phone can say "Paired" in this case, and the text of the laptop says what to do. In all other cases the laptop has the phone too when the phone says "Paired".

**5. Limits**

- One try at a time. The laptop refuses a second phone. A new try of the same phone (same ID) ends the old one and takes its place, because the laptop needs 30 to 35 seconds to see that a connection is lost.
- Message 1 must come within 10 seconds after the connection, message 3 within 10 seconds after message 2. The phone waits 10 seconds for message 2.
- 120 seconds for the comparison. The laptop counts them, from message 3. The phone waits 130 seconds for message 5, so the laptop always decides.
- **The laptop sends message 2 at most 5 times for each QR code.** Every try counts, also one that ends before the digits. After the 5th try pairing nearby is off, also the answers to the open search. Only the QR code works, until the user makes a new one. So a stranger has at most 5 chances in 1,000,000.
- The phone never tries again by itself.
- While the digits are on the screen, each side also watches the connection. When it closes, the digits go away at once. They also go away at once at "They don't match" and Cancel.
- The laptop opens no stream of its own. If it does, the phone closes the connection: a stranger could fill the memory of the phone with it.
- On the phone, no other app can cover the digits (Android 12 and newer).
- The name from the search comes from a stranger. The phone shows it alone on its own line, never inside its own sentence.
- "Codes match" has no focus at the start on the laptop, so that Enter or Space cannot confirm by accident.
- On both sides a click counts only for the digits that were on the screen at the click. In the first second after new digits "Codes match" does nothing. A stranger can take the place of the real phone at the moment of the click.
- The phone keeps its screen on from the digits to the end.

**6. When it does not work**

Refuse = close with code 403 and reason `not paired`. It is the same for every reason: pairing nearby is off, another phone is there, too many tries, a bad message, the time is over, or the user tapped "They don't match" on the laptop. On the phone, "They don't match", Cancel and leaving the screen close with code 1 and reason `cancelled`.

| Case | Phone | Laptop |
|---|---|---|
| Different digits | Cancel and suggest scanning the QR code. | Reject this attempt. |
| Refused or comparison expired | Offer another attempt. | Save nothing. |
| Connection lost before message 5 | Try again. | Save nothing. |
| Cancel after "Codes match" | Save nothing. | Roll back only this pending entry. |
| Five tries used | Scan the QR code. | Keep the QR code until it expires. |
| Both confirmed, but the reply to message 5 is lost | Check the saved computers. | Keep the confirmed phone, report uncertainty and log `pairing_unsure`. |

In the last case the laptop cannot know if the phone has the message. It keeps the phone, because the user confirmed it on both sides. Pairing again replaces the entry.

| On the list of the phone | What the user sees |
|---|---|
| No computer after 5 seconds | "No computers found. On your computer, open Settings → Phone". Search continues. The QR option stays visible. |
| No permission for the local network | the question of Android first |
| Two laptops with the same name | two rows. Only equal digits show that it is the right laptop. No digits or other digits: tap "They don't match" and take the other row |

**What a stranger in the same network can do:** see the name and the ID of the laptop while "Pair a phone" is open, put false names in the list, use up the 5 tries, and keep the laptop busy so that the phone of the user is refused. They cannot read or change a pairing. The QR code still works then.

### What each side saves

| Side | Saves | Where |
|---|---|---|
| Laptop | for each phone: ID, name, date of the pairing | settings of Only Whispers. Nothing here is secret |
| Phone | its own key, and for each laptop: ID, name, relay, addresses, waiting words from maranza-type | encrypted with Android's key store, not in backups |

- The same device again (same ID) replaces its old entry. There are never two entries with one ID.
- A name is text from another device. Cut it to 60 characters, remove control characters, and show it as text, never as HTML. The phone sends its model. The laptop sends `os.hostname()`.
- The laptop shows its phones with name and date, so the user sees when a strange phone is there.

### Remove a device

Ask before removal on either device. Cancel leaves the pairing alone.

- On the laptop: remove the phone from the list and close its open connections with 403 `unknown device`. The phone asks to pair again. The phone does not try its other laptop then.
- On the phone: the app forgets the laptop. It does not tell the laptop. The phone stays in the list of the laptop until the user removes it there.
- Phone lost: remove it on each laptop, and in the list of the relay.

### The relay later

The relay lets in only the IDs in its setting `DEVICES` (IDs with commas). An ID is not secret.

- The laptop knows all IDs that it needs: its own and those of its phones. Show a button "Copy the IDs for the relay" next to the relay setting. It copies `<own ID>,<ID of phone 1>,…`. The user adds them by hand to `DEVICES` in Cloudflare, once for each laptop.
- The laptop does not change the list by itself. For this it would need a Cloudflare key.
- A phone that is not in `DEVICES` works at home, but not in the office. So the first pairing must be at home: laptop on the hotspot of the phone.
- When the relay setting of the laptop changes, the user pairs the phone again, in any of the two ways. The phone then has the new address.

## Home and Dictionary

Only a fresh Home may try another computer before opening a library stream. An explicit tap on a computer opens just that computer. Bind all later work, including computer recordings, imports, retries and receipts, to the actual connection. Clear the view before changing libraries.

Use `only-whispers/library/1` after pairing. Each connection has one two-way stream. First send `hello`. While a page is visible, use one control connection. A second connection for audio or upload must send the same session token in its hello. There is one outstanding request per stream. Close both on switching, loss of access or leaving the app. Never store text, drafts, words, sound or operation tokens on the phone. Only words that the user adds in maranza-type wait there, encrypted, until each paired computer has them. They are the one write that is sent again after a lost answer, because `words.add` skips words that the computer has.

If all library connection attempts fail, probe only the originally requested computer once on `only-whispers/dictation/1`. Send the usual size followed by `{"v":1,"op":"libraryInfo"}` and finish. Send no sound. Only an authenticated old `failed` reply means an update is needed. A new receiver replies `{"library":[1]}`. Keep offline, busy and unpaired errors separate. The keyboard still uses its existing v1 header. Only a legacy connection test adds `test:true` and saves no history on a new computer.

### Wire format

Each library message has a four-byte unsigned big-endian size followed by one UTF-8 JSON object. Limit each to 256 KiB. Most requests fit 4096 bytes. No duplicate keys or unknown request fields. Reject malformed text. Start with `{"v":1,"n":1,"op":"hello"}`. Increase n for each request. Responses echo v and n. They contain `ok:true` with result fields or `ok:false,error` with a code. Versions, sequence and retryAfterMs are numbers. Revisions, counters, offsets and byte counts are decimal strings. Tokens and row handles are opaque. The computer alone supplies identity and access. An operation or take id is 16 random bytes as 32 lowercase hex digits. Never log any message or token.

A confirmed pairing gives the phone every supported action on this computer. This covers existing phones too. Ignore old feature choices. No new pairing or extra approval is needed. A pending attempt, an expired code or an unknown or removed phone cannot open a session. Disabling the feature or changing the pairing closes the old sessions. Check the pairing, current session and eligible data at every read, write, block and final reply.

The hello reply includes version, session, actions, h for Home, d for Dictionary, retention and canKeepSound. Actions are `record`, `home`, `create`, `discarded`, `words` and `changeWords`. Respect a smaller action list from an older computer. Offer recording when supported even if history is off. File import stays separate and still requires its own approval per file.

### Reads

| Request | Result |
|---|---|
| `history.list(discarded, cursor? or anchor?)` | h, items, next and previous. Up to 30. Use the first visible row as anchor after a change. |
| `history.get(row, field, rev?, part?, discarded?, copy?)` | A field named text, raw or review. Returns row, rev, value, previousPart, nextPart and an optional section token. A part holds at most 32 KiB of UTF-8. Never combine revisions. Use copy=true for a forward read that must keep the visible section valid. |
| `words.list(query?, cursor? or anchor?)` | d, items, next and previous. Search the whole list. Each item has wordHandle, spelling, more and part for a long word. |
| `words.get(wordHandle, d, part)` | value, previousPart and nextPart for a long spelling. |
| `changes(h?, d?, discarded?, row?, rev?, wordHandle?)` | Every five seconds, even while typing. Ask about a row and revision or one open word. Return visible list counters and the open item state unchanged, changed or gone. Remove hidden data immediately. |
| `audio.open(row, rev, discarded?)` | On a second stream only. Return format wav or webm and byteLength. `audio.read(offset,count)` returns length and then that many bytes, up to 65536. Zero means end. |

History items carry row, rev, at (UTC), status and actions. A list preview is never a full Copy source. Discarded items have no text. Pending, cancelled, private and deleted items stay hidden. Recovery keeps the restricted origin. Playback and reading a saved review require sound. A phone can never write a spoken-word review, mark silence or remove the review. Only the desktop recording screen in development mode can do that. Edit and Delete need separate checks. No request may contain a local path.

### Changes

Confirm every removal on the acting phone, including a word, a transcript with its saved audio or a discarded recording. Cancel sends no change. Never delete a batch or restore permanently deleted data.

Each write has a new operation token. Use `history.create(text)`, `history.edit(row,rev,text,section?)`, `history.delete(row,rev)` and `history.retry(row,rev,recover?)`. Include discarded when using that view. An empty review means silence. A null review means none was saved. Recheck the revision the user opened. Keep raw text on Edit. For Dictionary use `words.add(d,words)`, `words.rename(d,wordHandle,word)` and `words.remove(d,wordHandle)`. Never replace the list. A stale change writes nothing.

For a long field send `text.begin(action,field,byteLength,base)`. Base holds the other request fields, including operation for a write. Use `text.part(transfer,offset,length)` plus exactly that many bytes and wait for each acknowledgement. End with `text.finish(transfer,total)`. A batch uses commas or newlines. One validated value commits once. Control messages cannot contain audio. A block has 1 to 65536 bytes.

Use `operation.status(operation,action)` to check work and `operation.cancel(operation,action)` to stop pending work. Check status after loss while the same pairing remains authorized. Do not retry a write. A completed change cannot be recalled. Receipts expire after ten minutes.

### Recording

With **This phone** selected, Home can record without a computer. Keep the result in memory for Copy. No library request, history entry or automatic paste. The protocol below applies only to computer recordings.

Only after hello, send `origin:"app"` and id in the usual dictation header. Stop ends the sound. Back and Discard ask before abandoning a take, even after Stop while sound or text is still in transit. Cancel lets it finish. The app always shows the ten-minute limit. Return the same id, stored and, on failure to save, saveReason. No pending handle. Leave the recording hidden on both sides until the final close decision. Unknown is never a normal close. Cancel hides the row even if a sound file is busy. After publication `history.fromTake(id)` returns the exact visible row and revision for ten minutes with Home access. Never guess from the newest row. Show final text in memory even when saving is off. Never paste from the app.

For a new app recording only, include `"replyParts":1`. Keep the single JSON reply for all errors and for results up to 1,000,000 encoded bytes. Older desktops can still return `too_large`. Never send parts to a keyboard or a phone that did not ask for them.

For a larger success, return parts on the same recording stream. Use the four-byte library size and 256 KiB limit per JSON object. Start at `n:0` and count by one. Each part has exactly `id`, `n`, a nonempty `text` and a boolean `last`. Split only between Unicode characters. Only the last part adds `language:"en"`, `stored` and, if unsaved, `saveReason` (`history_off`, `not_ready` or `failed`). End the stream immediately. Show the joined text only after that end, in memory. Drop incomplete or invalid replies. This needs the original pairing and control session, even when history is off. It gives no access to other recordings.
