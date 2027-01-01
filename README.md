# Only Whispers for Android

Dictate on your phone with the [maranza-type](https://github.com/raythurnvoid/maranza-type) keyboard.
Your computer turns speech into text. If no computer answers, your phone can write the text itself
with a small speech model. Dictation works only with maranza-type.
With a newer desktop app, you can also open recordings, edit transcripts
and manage Dictionary words from your phone.

## What you need

- An ARM64 Android phone running Android 10 or later.
- The [maranza-type](https://github.com/raythurnvoid/maranza-type) keyboard on the phone.
- For the best text, a computer running [Only Whispers](https://github.com/raythurnvoid/only-whispers/releases/latest).
  Keep it awake with the app open and speech recognition ready.
  Both devices must be on the same local network for pairing.
- Without a computer, download the speech model for your phone (38 MB) in **Setup**.

| Desktop version | Phone features |
| --- | --- |
| 0.1.80 | Nearby pairing and dictation. Home can ask you to update the computer. |
| 0.1.83 or later | Also use Home, recording in the app, Dictionary and, on Windows, a saved Tailscale connection. |

For a new setup, use desktop 0.1.83 or later.
For Tailscale, enable it on both devices and connect nearby first.

## Install and set up

1. On your phone, open [Android releases](https://github.com/raythurnvoid/only-whispers-mobile/releases/latest).
   Under **Assets**, download the file that ends in `.apk`. The `.sha256` file is a checksum.
   Open the APK. If Android asks, allow installs from that source. You can turn that permission off afterwards.
2. Open Only Whispers on the phone. **Setup** opens. Both rows are optional.
   **Computer** pairs a computer, see below. **Speech on this phone** downloads the speech model.
3. Tap **Home**. Then dictate with maranza-type.

## Pair a computer

1. On the computer, open **Settings → Phone**. Turn on **Dictate on your phone** (0.1.80)
   or **Connect phones** (0.1.83). If you see a Windows Firewall prompt here, choose **Allow**.
   Choose **Pair a phone** and leave that page open.
   On 0.1.80, ignore the old message that the phone app is not public yet.
2. On the phone, tap **Search** in **Setup**. Allow local network access if asked.
   To add another computer, tap the current computer name in Home and choose **Pair another computer**.
3. Choose your computer. Tap **Codes match** on both devices only if all six digits match.
   Or tap **Scan QR code**, allow camera access and scan the code on the computer.

To open **Setup** again after pairing, tap the computer name at the top of Home, then **Setup**.
On desktop 0.1.80, an update message in Home does not block dictation.

## Speech on this phone

The speech model ([TinyASR](https://github.com/dkaraush/tinyasr)) is a free, optional download of 38 MB.
Your speech stays on the phone. The app checks the speed of your phone once, after the download.
If the phone is too slow, it deletes the model. You can also remove it in **Setup**.

- It writes when no computer is ready. It also takes over when a computer fails during a take or
  needs too long. Then it uses the recording, so you do not speak again.
- It knows English, Italian and Portuguese. It finds the language for each take.

A computer gives better text. Know these limits of the phone model:

- In our laptop tests with 125 public recordings, 9.1% of the words were wrong. Clear reading had
  4% to 10% errors, European Portuguese 13.5%, and everyday recordings of English 25%.
- These tests told the model the language. The app must find it, and was right for 120 of the 125.
- Speak close to the phone. Quiet speech gives more wrong words.
- It can still leave out a sentence without a message, mostly with quiet speech or in the middle of a
  take. In our laptop tests with pauses between sentences this happened in 6 of 420 quiet takes, and
  in none of 420 takes with normal sound.
- Use one language in each take. With two, most of the second one is lost.
- Very short takes can get the wrong language.

## Choose a computer

Tap the computer name in Home to see your computers. The open list tests each one, without sound.
Tap a computer to open it in Home. Drag the computers into the order in which maranza-type tries them.
The first one that is ready gets the dictation. This never moves a recording or sends a take twice.

## Background checks

With a paired computer, opening the app or maranza-type starts background checks,
so that a dictation starts faster. They use more battery. They pause when the phone locks or
the screen goes off. They never use the microphone. Android can stop them.
If you see the notification, you can also tap **Stop** there.

## Google speech

Without a computer and without the speech model, maranza-type can open Google speech through this app
and go back. Google needs the Only Whispers keyboard turned on in the Android settings, and one press
on **Record** in Home to allow the microphone.

It prefers on-device speech and writes only in your phone's language. The regular Google service may
send speech online. **Allow Google** lets it start automatically now and later. Without it you can cancel
before any speech goes online. Sometimes Google hears only a part. The app still writes it and says so.
Google results go to the text field only. They never become a recording in Home.

## Where your data goes

Pair only a phone you trust. Desktop 0.1.83 also gives previously paired phones access
to transcripts, saved audio and Dictionary words. This includes editing and deleting.
Remove phones you no longer trust on the computer before upgrading.

For computer dictation, audio goes to the computer shown in maranza-type while you speak.
The computer sends the text back. Its settings control what it saves and whether it
sends audio or text to online services.
The speech model on your phone sends nothing. The app downloads it from Hugging Face.
A recording stays in memory only until its text is there.
Recordings, edits, word changes and files you import stay with the computer shown in Home.
Words you add in maranza-type can also go to the Dictionary of every paired computer. Until then they wait encrypted on the phone.
Pairing details are encrypted on the phone. Text you copy goes to Android's clipboard.

## Update

Open the newer APK from the same releases page and choose **Update**.
Keep the existing app installed to keep your paired computers.

[Build and release](RELEASING.md) · [Protocol](CONTRACT.md) · [MIT licence](LICENSE) · [Third-party notices](THIRD_PARTY.md)
