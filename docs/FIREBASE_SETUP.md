# Cloud sync setup (favourites + watch history across devices)

The app is **local-first**: it works fully offline with no Firebase. Cloud sync activates only once
you drop a `google-services.json` into `app/`. Until then the sync layer is a safe no-op.

## One-time setup (~10 min)

1. **Firebase project:** `slickstream-b812f` (number `822693125575`). The web, Android and TV OAuth
   clients must all live in THIS project, or Firebase rejects the Google token and nothing syncs.
2. **Add an Android app** to the Firebase project:
   - Package name: `com.slickstream`
   - Debug SHA-1: `5A:10:ED:A9:32:BD:1A:F6:29:CF:C5:DC:52:DB:9C:1D:78:C9:E9:3C`
3. **Download `google-services.json`** and place it at `app/google-services.json`.
   (The Gradle build auto-detects it and applies the google-services plugin — no other change.)
4. **Authentication → Sign-in method → enable Google.**
5. **Firestore Database → Create database** (Production mode), then deploy the rules in
   [`firestore.rules`](../firestore.rules). Never edit them in the console; the file is the source.

   ```sh
   npx -y firebase-tools login
   npx -y firebase-tools deploy --only firestore:rules
   ```

6. Rebuild + install:
   ```sh
   JAVA_HOME=~/android-dev/jdk-17.0.19+10 ANDROID_HOME=~/Android/Sdk ./gradlew installDebug
   ```

## How it works

- On Google sign-in the app exchanges the ID token for a Firebase Auth session, so data is keyed by
  the Firebase `uid`.
- Everything lives under `users/{uid}/`; removals travel as `{deleted: true}` docs, so every device
  needs v1.7.0 or newer for them.
- `pairing/{code}` is the short-lived mailbox that signs a TV in from the phone.
  The phone must be linked for sync: if it says sync is paused, sign in again before linking a TV.
