# Only Whispers for Android

Use your phone as a voice keyboard. Your computer turns speech into text.
If no computer answers, the keyboard checks for Google speech on your phone.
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
   You can also open **Keyboard setup** before pairing.
   On desktop 0.1.80, an update message in Home does not block the keyboard.
2. Tap **Turn on** to enable Only Whispers in Android's keyboard settings.
   Return to the app and allow microphone access. Skip steps already marked done.
3. In a notes app, tap a text field. Use Android's keyboard switcher to choose **Only Whispers**.
   Wait for the keyboard to show the destination and **Listening**. Speak, then tap **Stop**.
   The text goes into the field. If prompted, tap the field again.

## Choose a computer

Tap the computer name in the voice keyboard or Home to set your preference for both.
The microphone stays off during the check and while you choose before speaking.
If you are already speaking, keep recording or confirm that you want to discard the take and start again.
After Stop, let that computer finish.

The keyboard and a fresh Home try your preferred computer first, including its saved
routes and Tailscale when available. If it cannot connect, the phone tries your other
paired computers. The screen shows which computer it uses. Your preference stays the same.
To check one computer on its own, tap its name in the app’s list.

## Start the keyboard faster

After pairing, turn on **Keep computers ready** in **Keyboard setup**. This uses
more battery. While the phone is awake and unlocked, Only Whispers checks paired
computers in parallel. Checks use no microphone. They pause when the screen goes off.

On a mic tap, the keyboard uses your preferred computer if ready. It can use
another ready one while the first is still connecting. If none answers promptly,
it tries Google speech. Wait for **Listening** before speaking.

Turn checks off in **Keyboard setup** or tap **Stop** in the notification.
Notifications are optional. If Android stops the service or you restart the
phone, turn checks on again.

## Google speech in the keyboard

If no computer connects, even before pairing, the keyboard looks for Google's system
speech services. It prefers on-device speech for the phone's language. Wait for
**Listening**. Google can finish when you pause. You can also tap **Stop** or **Cancel**.

The regular Google service may send speech online. **Allow Google** lets it start
automatically now and on future attempts when no computer or on-device model is
available. Turn it off in **Keyboard setup**. If Google speech is missing or the
language is unavailable, connect a computer or check Google's speech settings.
Google results go to the text field only. They never become a recording in Home.

## Where your data goes

Pair only a phone you trust. Desktop 0.1.83 also gives previously paired phones access
to transcripts, saved audio and Dictionary words. This includes editing and deleting.
Remove phones you no longer trust on the computer before upgrading.

For computer dictation, audio goes to the computer shown in the keyboard while you speak.
The computer sends the text back. Its settings control what it saves and whether it
sends audio or text to online services.
Recordings, edits, word changes and files you import stay with the computer shown in Home.
Pairing details are encrypted on the phone. Text you copy goes to Android's clipboard.

## Update

Open the newer APK from the same releases page and choose **Update**.
Keep the existing app installed to keep your paired computers.

[Build and release](RELEASING.md) · [Protocol](CONTRACT.md) · [MIT licence](LICENSE) · [Third-party notices](THIRD_PARTY.md)
