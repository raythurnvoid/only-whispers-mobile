# Only Whispers for Android

Use your phone as a voice keyboard. Your computer turns speech into text.
With a newer desktop app, you can also open recordings, edit transcripts
and manage Dictionary words from your phone.

## What you need

- An ARM64 Android phone running Android 10 or later.
- A computer running [Only Whispers](https://github.com/raythurnvoid/only-whispers).
  Keep it awake with the app open and speech recognition ready.
- Both devices on the same local network for pairing.

| Desktop version | Phone features |
| --- | --- |
| 0.1.80 | Nearby pairing and keyboard dictation. Home can ask you to update the computer. |
| 0.1.83 or later | Also use Home, recording in the app, Dictionary and, on Windows, a saved Tailscale connection. |

These are the public desktop versions to use. Check the desktop releases for availability.
For Tailscale, enable it on both devices and connect nearby first.

## Install and pair

1. On your phone, download the APK from [Android releases](https://github.com/raythurnvoid/only-whispers-mobile/releases/latest).
   Open it. If Android asks, allow installs from that source. You can turn that permission off afterwards.
2. On the computer, open **Settings → Phone**. Turn on **Dictate on your phone** (0.1.80)
   or **Connect phones** (0.1.83), then choose **Pair a phone**.
3. Open Only Whispers on the phone. Allow local network access if asked.
   If you already have a computer, tap its name and choose **Pair another computer**.
4. Choose the computer nearby. Check that the six digits match on both screens before confirming.
   You can also tap **Scan QR code** and scan the code on the computer.
5. To dictate in other apps, open the computer picker and tap **Keyboard setup**.
   Enable Only Whispers, allow microphone access and switch to its keyboard in a text field.

## Where your data goes

Pair only a phone you trust. Desktop 0.1.83 also gives previously paired phones access
to transcripts, saved audio and Dictionary words. This includes editing and deleting.
Remove phones you no longer trust on the computer before upgrading.

Home uses the selected computer. The keyboard can try another saved computer
if the first one cannot be reached. Audio goes to the computer while you speak.
The computer sends the text back and uses its own settings for processing and storage.
Edits, word changes and files you import go to the computer too.
Pairing details are encrypted on the phone. Text you copy goes to Android's clipboard.

## Update

Open the newer APK from the same releases page and choose **Update**.
Keep the existing app installed to keep your paired computers.

[Build and release](RELEASING.md) · [Protocol](CONTRACT.md) · [MIT licence](LICENSE) · [Third-party notices](THIRD_PARTY.md)
