# Iwara Downloader (Android 16 / API 36)

Android app (Kotlin + Jetpack Compose) for downloading videos and images from Iwara (iwara.tv),
built the same way as the X Downloader app.

## Build
Push to GitHub: the included workflow (.github/workflows/build-apk.yml) builds a debug APK
(Actions tab > run > Artifacts > IwaraDownloader-debug-apk). Or open in Android Studio.

## Use
1. Paste (or share) an Iwara video link (`iwara.tv/video/...`) or image link (`iwara.tv/image/...`).
   The format switches to **Image (Original)** automatically for image posts. iwara.ai links work too.
2. Videos: choose MP4 / GIF / MP3. **Fetch Formats** lists the available qualities (source, 540, 360).
   Images: every image of the post is saved in its original format.
3. Tap **Download**. Files land in Downloads/IwaraDownloader together with the single
   iwara_downloader_history.log. Duplicate names get _1, _2, ... suffixes.
4. Private or login-only items: tap **Log in** and enter your Iwara email and password
   (stored on the device only). Public items need no account.
5. If video downloads stop working, tap **Update yt-dlp** (nightly channel). Iwara changes its API from time to time
   and yt-dlp needs to follow.

The history log can also be an existing file of yours: tap **Pick existing history file** and choose it
(Android only lets the app edit files it created, so this is how it gets access to any other .log).
The app then reads and updates that exact file; **Use the app's own history file instead** goes back.
Each post is logged once under its canonical link (`https://www.iwara.tv/video/<id>` or `/image/<id>`).

## How it works
- Videos / GIF / MP3  -> Iwara API via OkHttp (video info + direct file links), then youtubedl-android
                         (bundled yt-dlp + Python + ffmpeg) downloads/converts that direct link.
                         yt-dlp's own Iwara extractor is not used: its API calls need browser impersonation
                         (curl_cffi), which the bundled yt-dlp on Android cannot provide
- GIF / MP3 steps     -> yt-dlp --recode-video gif (same filter chain as the X app) / -x --audio-format mp3
- Images              -> OkHttp + Iwara API (/image/<id>, originals from i.iwara.tv); API login when an account is set
- Account             -> Iwara API login (Iwara does not use cookies.txt)
- iwara_downloader_history.log -> "url|format" file, stored in Downloads/IwaraDownloader
- Clipboard monitor   -> checks clipboard on app focus + Android Share target
- Unicode names       -> Chinese/Japanese/Korean (and emoji) in uploader/title are kept in file names, same as the
                         desktop app: only characters Android forbids (\ / * ? : " < > | and control characters) are
                         removed, cutting never splits a character, and names are capped at 200 UTF-8 bytes. yt-dlp
                         writes to a plain ASCII temp name; the real name is applied when the file is saved to Downloads
- Login tokens        -> the Iwara login is cached (user token + access token, until shortly before expiry) instead of
                         logging in on every request, which triggered Iwara's "toomanyrequests" limit. A 401 drops the
                         cached token and retries once. If Iwara still rate-limits, the error says to wait a few minutes
- Download speed       -> video/GIF/MP3 direct links are fetched through the bundled aria2c (16 connections, 1 MB pieces)
                         via yt-dlp's external-downloader option. If aria2c is unavailable or fails, the same download is
                         retried once with yt-dlp's normal downloader
