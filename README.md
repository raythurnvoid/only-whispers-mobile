# Only Whispers for Android

Use your phone as a voice keyboard. Your computer turns speech into text.
With a newer desktop app, you can also open recordings, edit transcripts
and manage Dictionary words from your phone.

## What you need

- An ARM64 Android phone running Android 10 or later.
- A computer running [Only Whispers](https://github.com/raythurnvoid/only-whispers/releases/latest).
  Keep it awake with the app open and speech recognition ready.
- Both devices on the same local network for pairing.

| Desktop version | Phone features |
| --- | --- |
| 0.1.80 | Nearby pairing and keyboard dictation. Home can ask you to update the computer. |
| 0.1.83 or later | Also use Home, recording in the app, Dictionary and, on Windows, a saved Tailscale connection. |

For a new setup, use desktop 0.1.83 or later.
For Tailscale, enable it on both devices and connect nearby first.

## Install and pair

1. On your phone, open [Android releases](https://github.com/raythurnvoid/only-whispers-mobile/releases/latest).
   Under **Assets**, download the file that ends in `.apk`. The `.sha256` file is a checksum.
   Open the APK. If Android asks, allow installs from that source. You can turn that permission off afterwards.
2. On the computer, open **Settings → Phone**. Turn on **Dictate on your phone** (0.1.80)
   or **Connect phones** (0.1.83). If you see a Windows Firewall prompt here, choose **Allow**.
   Choose **Pair a phone** and leave that page open.
   On 0.1.80, ignore the old message that the phone app is not public yet.
3. Open Only Whispers on the phone. Allow local network access if asked.
   For your first computer, tap **Search or scan a QR code**.
   To add another, tap the current computer name in Home and choose **Pair another computer**.
4. Choose your computer. Tap **Codes match** on both devices only if all six digits match.
   Or tap **Scan QR code**, allow camera access and scan the code on the computer.

## Dictate your first message

1. In Home, tap the computer name at the top, then **Keyboard setup**.
   On desktop 0.1.80, an update message in Home does not block the keyboard.
2. Tap **Turn on** to enable Only Whispers in Android's keyboard settings.
   Return to the app and allow microphone access. Skip steps already marked done.
3. In a notes app, tap a text field. Use Android's keyboard switcher to choose **Only Whispers**.
   Recording starts when you switch. Wait for **Listening**, speak, then tap **Stop**.
   The text goes into the field. If prompted, tap the field again.

## Choose a computer

Tap the computer name in the voice keyboard or Home to set your preference for both.
While the keyboard is looking for a computer, you can change the choice and keep speaking.
If audio is already going to a computer, choose **Discard and restart** to speak again on another one.
After Stop, let that computer finish.

The keyboard and a fresh Home try your preferred computer first, including its saved
routes and Tailscale when available. If it cannot connect, the phone tries your other
paired computers. The screen shows which computer it uses. Your preference stays the same.
To check one computer on its own, tap its name in the app’s list.

## Where your data goes

Pair only a phone you trust. Desktop 0.1.83 also gives previously paired phones access
to transcripts, saved audio and Dictionary words. This includes editing and deleting.
Remove phones you no longer trust on the computer before upgrading.

Audio goes to the computer shown in the keyboard while you speak.
The computer sends the text back. Its settings control what it saves and whether it
sends audio or text to online services.
Recordings, edits, word changes and files you import stay with the computer shown in Home.
Pairing details are encrypted on the phone. Text you copy goes to Android's clipboard.

## Update

Open the newer APK from the same releases page and choose **Update**.
Keep the existing app installed to keep your paired computers.

[Build and release](RELEASING.md) · [Protocol](CONTRACT.md) · [MIT licence](LICENSE) · [Third-party notices](THIRD_PARTY.md)
