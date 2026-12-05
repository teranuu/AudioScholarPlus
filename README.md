# AudioScholarPlus

AudioScholarPlus turns lecture recordings and uploaded materials into study content. The repository contains a Spring Boot API, a React web app, and an Android app. Recordings and generated content are stored through Nhost Storage and Firebase Firestore; AI processing uses Gemini, with an optional Deepgram transcription provider.

<p align="center">
  <img src="logo/audioscholar_plus_transparent.png" alt="AudioScholarPlus logo" width="360">
</p>

## What the apps do

- **Android:** Record and play audio locally, including while offline; upload recordings when connected; view processed content and recommendations.
- **Web:** Upload audio with an optional PowerPoint, or combine 2–5 audio, video, and document sources in one job. Choose **Notes**, **Study Material**, or **Review Material** (flashcards).
- **Both clients:** Sign in with email/password, Google, or GitHub; browse recordings and summaries, manage notes and profile information, and access subscription and admin screens.
- **Backend:** Processes uploads and transcription, generates summaries and study content, stores files in Nhost and metadata in Firestore, and fetches YouTube recommendations. Processing needs a running RabbitMQ broker with the default local configuration.

AI processing and cloud content require an internet connection. Generated material should be reviewed against the original lecture.

## Repository layout

| Path | Purpose |
| --- | --- |
| [`backend/audioscholar`](backend/audioscholar) | Spring Boot 3.5.8 API and processing workers |
| [`frontend_web/audioscholar-app`](frontend_web/audioscholar-app) | React 19 and Vite 6 web app |
| [`frontend_mobile/AudioScholar`](frontend_mobile/AudioScholar) | Kotlin and Jetpack Compose Android app |
| [`docs`](docs) | Project and research documentation |

## Run locally

You need **JDK 21** for the backend, a current **Node.js 20+** installation and npm for the web app, and **Android Studio with the Android SDK** for mobile development. Set up a Firebase project, an Nhost Storage project, API keys for the services you use, and a local RabbitMQ broker for asynchronous processing. The Android project targets API 35 and supports Android 7.0 (API 24) and above.

### Backend

From the repository root:

```bash
cd backend/audioscholar
cp .env.example .env
./mvnw spring-boot:run
```

On Windows, use `Copy-Item .env.example .env` and `./mvnw.cmd spring-boot:run` in PowerShell. The Maven wrapper is included, so a separate Maven installation is unnecessary.

Fill in `.env` before starting, and add `GOOGLE_AI_API_KEY` (it is referenced by the application but absent from the template). The main settings are:

| Setting | Purpose |
| --- | --- |
| `NHOST_STORAGE_URL`, `NHOST_ADMIN_SECRET` | File storage |
| `FIREBASE_SERVICE_ACCOUNT_BASE64` | Firebase Admin credentials; alternatively use `FIREBASE_SERVICE_ACCOUNT_JSON` or `GOOGLE_APPLICATION_CREDENTIALS` |
| `GOOGLE_AI_API_KEY` | Gemini API key used by processing services |
| `GEMINI_API_KEYS` | Comma-separated keys for Gemini key rotation, when used |
| `YOUTUBE_API_KEY` | Video recommendations |
| `JWT_SECRET` | Backend token signing |
| `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`, `GITHUB_CLIENT_ID`, `GITHUB_CLIENT_SECRET` | OAuth sign-in |
| `AUDIO_TRANSCRIPTION_PROVIDER`, `DEEPGRAM_API_KEY` | Optional Deepgram transcription; the default provider is Gemini |

The backend loads `.env` from its working directory and defaults to the `local` Spring profile. Its HTTP API runs on `http://localhost:8080` by default. RabbitMQ defaults to `localhost:5672` with `guest` / `guest`; change the Spring RabbitMQ settings for another broker. See [`backend/audioscholar/.env.example`](backend/audioscholar/.env.example) for the full configuration template. Keep credentials out of version control.

### Web app

In another terminal, from the repository root:

```bash
cd frontend_web/audioscholar-app
npm ci
npm run dev
```

Create `frontend_web/audioscholar-app/.env.local` with your Firebase web app values:

```dotenv
VITE_API_URL=http://localhost:8080
VITE_FIREBASE_API_KEY=your-firebase-api-key
VITE_FIREBASE_AUTH_DOMAIN=your-firebase-auth-domain
VITE_FIREBASE_PROJECT_ID=your-firebase-project-id
VITE_FIREBASE_STORAGE_BUCKET=your-firebase-storage-bucket
VITE_FIREBASE_MESSAGING_SENDER_ID=your-firebase-messaging-sender-id
VITE_FIREBASE_APP_ID=your-firebase-app-id
```

`VITE_API_URL` defaults to `http://localhost:8080/` if omitted. Vite normally serves the app at `http://localhost:5173`; use the URL printed in the terminal if that port is occupied. To check the web app, run `npm run lint` and `npm run build`. More detail is in the [web documentation](frontend_web/audioscholar-app/docs/README.md).

### Android app

Open `frontend_mobile/AudioScholar` in Android Studio and sync Gradle. Add your Firebase Android configuration at `frontend_mobile/AudioScholar/app/google-services.json`. If you use GitHub sign-in, put its client ID in `frontend_mobile/AudioScholar/local.properties`:

```properties
GITHUB_CLIENT_ID=your-github-oauth-client-id
```

For local backend testing, update `LOCAL_URL` in [`ServerConnectionManager.kt`](frontend_mobile/AudioScholar/app/src/main/java/edu/cit/audioscholar/network/ServerConnectionManager.kt) to `http://10.0.2.2:8080/` for an emulator, or to your computer's reachable LAN address for a physical device. The current connection manager checks its hardcoded development URL before `LOCAL_URL`, then its production URL, and chooses the first healthy server. Although the Gradle build defines `BASE_URL` from `local.properties`, runtime server selection currently does not use it. Then run the `app` configuration in Android Studio. See the [mobile documentation](frontend_mobile/AudioScholar/docs/README.md).

## Documentation and team

Project specifications and research material are in [`docs`](docs). The original [use case and interface designs](https://www.figma.com/design/5cqAE14jvnfFDlKbqHObr7/AudioScholar?node-id=24-2315) are on Figma.

Adviser and lead: Ralph P. Laviste. Group adviser: Jasmine A. Tulin. Proponents: Math Lee L. Biacolo, John Duterte Terence, John Nathan Orlanes, Claive Justin Barrientos, and Christian Brent Alpez.

## License

Distributed under the [MIT License](LICENSE).
