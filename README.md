# Only Whispers for Android

Use your phone as a voice keyboard. Your computer turns speech into text.
If no computer answers, your phone can write the text itself with a small speech model.
Without that model, the keyboard checks for Google speech on your phone.
With a newer desktop app, you can also open recordings, edit transcripts
and manage Dictionary words from your phone.

## What you need

- An ARM64 Android phone running Android 10 or later.
- For the best text, a computer running [Only Whispers](https://github.com/raythurnvoid/only-whispers/releases/latest).
  Keep it awake with the app open and speech recognition ready.
  Both devices must be on the same local network for pairing.
- Without a computer, download the speech model for your phone (38 MB) in **Setup**, or use Google speech.

| Desktop version | Phone features |
| --- | --- |
| 0.1.80 | Nearby pairing and keyboard dictation. Home can ask you to update the computer. |
| 0.1.83 or later | Also use Home, recording in the app, Dictionary and, on Windows, a saved Tailscale connection. |

For a new setup, use desktop 0.1.83 or later.
For Tailscale, enable it on both devices and connect nearby first.

## Install and set up

1. On your phone, open [Android releases](https://github.com/raythurnvoid/only-whispers-mobile/releases/latest).
   Under **Assets**, download the file that ends in `.apk`. The `.sha256` file is a checksum.
   Open the APK. If Android asks, allow installs from that source. You can turn that permission off afterwards.
2. Open Only Whispers on the phone. **Setup** opens. Tap **Turn on** to enable the keyboard in
   Android's settings. Return to the app and tap **Allow** for the microphone.
3. Both other rows are optional. **Computer** pairs a computer, see below.
   **Speech on this phone** downloads the speech model.
4. Tap **Start dictating** and try it in the text field.

## Pair a computer

1. On the computer, open **Settings → Phone**. Turn on **Dictate on your phone** (0.1.80)
   or **Connect phones** (0.1.83). If you see a Windows Firewall prompt here, choose **Allow**.
   Choose **Pair a phone** and leave that page open.
   On 0.1.80, ignore the old message that the phone app is not public yet.
2. On the phone, tap **Search** in **Setup**. Allow local network access if asked.
   To add another computer, tap the current computer name in Home and choose **Pair another computer**.
3. Choose your computer. Tap **Codes match** on both devices only if all six digits match.
   Or tap **Scan QR code**, allow camera access and scan the code on the computer.

## Dictate your first message

1. In a notes app, tap a text field. Use Android's keyboard switcher to choose **Only Whispers**.
2. Wait for the keyboard to show the destination and **Listening**. Speak, then tap **Stop**.
   The text goes into the field. If prompted, tap the field again.

To open **Setup** again after pairing, tap the computer name at the top of Home, then **Setup**.
On desktop 0.1.80, an update message in Home does not block the keyboard.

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

Tap the computer name in Home or the voice keyboard to choose a computer for both.
The keyboard shows the current computer first, then other ready computers. It shows
computers being checked and disconnected computers below them. Only ready computers
can be picked. Before you speak, the microphone stays off while you choose.
During a recording, keep it or confirm that you want to discard it and speak again.

If the current computer stops answering, the keyboard remembers the first available
replacement. It stays there when the old computer returns. This does not move Home,
change a recording or send a take twice. A fresh Home still tries your last manual
choice first. Tap a computer in Home to check it on its own.

## How the keyboard starts

With the keyboard set up, opening the app or using the voice keyboard starts
background checks. These use more battery. They pause when the phone locks or
the screen goes off. Checks never use the microphone. Android can stop the
service. If you see its notification, you can also tap **Stop** there.

On a tap, the keyboard can use a ready computer while the current one is still
connecting. A pending check alone does not change the saved choice. If no computer
answers promptly, it uses the speech model on your phone, or else Google speech. Wait for **Listening** before speaking.

## Google speech in the keyboard

If no computer connects and the speech model is not on your phone, the keyboard looks for
Google's system speech services. It prefers on-device speech.
Google writes only in your phone's language. Wait for
**Listening**. Google can finish when you pause. You can also tap **Stop** or **Cancel**.
Sometimes Google hears only a part. The keyboard still writes it and says so.

The regular Google service may send speech online. **Allow Google** lets it start
automatically now and on future attempts when no computer or on-device model is
available. Earlier grants still apply. Without a grant you can cancel before
any speech goes online. If Google speech is missing or the
language is unavailable, connect a computer or check Google's speech settings.
Google results go to the text field only. They never become a recording in Home.

## Use it from maranza-type

The [maranza-type](https://github.com/raythurnvoid/maranza-type) keyboard can send speech
to your computer through this app. It stays open while you speak. If no computer answers or it
fails, the speech model on your phone writes the text. No other app can use this connection.

Without a computer and without that model, newer versions of Maranza open this voice keyboard for you.
It uses Google speech and goes back to Maranza. For this, turn on the Only Whispers keyboard in the
keyboard settings of Android.

In the computer list, open the menu of a computer and tap **Move up** or **Move down**.
Maranza prefers the computers in this order.

## Where your data goes

Pair only a phone you trust. Desktop 0.1.83 also gives previously paired phones access
to transcripts, saved audio and Dictionary words. This includes editing and deleting.
Remove phones you no longer trust on the computer before upgrading.

For computer dictation, audio goes to the computer shown in the keyboard while you speak.
The computer sends the text back. Its settings control what it saves and whether it
sends audio or text to online services.
The speech model on your phone sends nothing. The app downloads it from Hugging Face.
A recording stays in memory only until its text is there.
Recordings, edits, word changes and files you import stay with the computer shown in Home.
Pairing details are encrypted on the phone. Text you copy goes to Android's clipboard.

## Update

Open the newer APK from the same releases page and choose **Update**.
Keep the existing app installed to keep your paired computers.

[Build and release](RELEASING.md) · [Protocol](CONTRACT.md) · [MIT licence](LICENSE) · [Third-party notices](THIRD_PARTY.md)
