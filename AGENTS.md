# Only Whispers for Android

## Review each batch

Keep the usual checks. Always have independent judges review the whole change once. Judges give a verdict with evidence and specific fixes. They do not start more reviews. Check correctness, regressions, missing work, scope creep and needless code or tests. Separate real security, privacy, copyright and license duties from needless steps. For UI changes, inspect the rendered screens and walk the flow as a new user. Check layout, missing states, warnings and plain, brief wording.

## Work on main

Commit on `main` and push to `origin/main`. Do not create branches or pull requests. Push only work that passed its checks. A push is not a release: a release still needs its tag and a check on the phone.

## Use the real phone

Test and show the app on the user's connected phone, never on an emulator. Install each signed build that passed its checks on the phone at once, over the old one, so the user can try it. Never uninstall the app or clear its data: that deletes the pairing. Do not wait for the user to ask, and do not wait for an answer on a routine choice.
