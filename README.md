# Music Transfer

An Android app that backs up your YouTube Music library and keeps it in sync with Spotify.

- **Backup:** saves your liked songs and playlists on the phone, and keeps a record of songs that later disappear.
- **Two-way sync:** likes and playlists added on one service are added to the other, once a day or when you ask.
- **Only ever adds:** deleting a song on one side doesn't delete it on the other, and it isn't put back.
- **Careful matching:** a live version, remix or cover isn't treated as the same song. Uncertain matches go on a list for you to review.

## Set up

1. Build and install (JDK 17, Android 8.0 and up):

   ```sh
   ./gradlew testDebugUnitTest   # matching, syncing and page parsing
   ./gradlew installRelease      # phone connected with USB debugging on
   ```

2. Sign in to YouTube Music inside the app.
3. For Spotify, create a free app in the [Spotify developer dashboard](https://developer.spotify.com/dashboard) with the redirect URI `aswin-music-transfer://callback`, then paste its Client ID into Music Transfer. It never needs the client secret.

## Privacy

There is no server: your library and logins stay on the phone. After sign-in, the app deletes the cookies for the rest of your Google account and keeps only YouTube's.

## Limits

YouTube Music has no official API, so this uses the same requests as its website and can break when they change. Spotify doesn't let apps read some playlists. Not affiliated with either company.
