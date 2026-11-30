package app.pupu.watch.client.youtube

/**
 * Offline checks for YouTube URL canonicalization: every watch form must reduce to its bare
 * video id before extraction. Playlist/tracking params (`&list=RD…`, `&start_radio=1`, `&pp=`)
 * make YouTube serve a mixlist page where NewPipe finds no streams — resolution then fails and
 * the player falls back to the embed iframe, which shows «playback on other websites has been
 * disabled by the video owner» for videos that embed perfectly well.
 *
 * Network-independent, so it runs in verify-all-local (unlike youtubeExtractionProbe).
 */
fun main() {
    val id = "oxA1AoGN1og"

    check(YouTubeStreamResolver.videoIdOf(id) == id) { "Bare id passes through" }
    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/watch?v=$id") == id)
    check(
        YouTubeStreamResolver.videoIdOf("https://www.youtube.com/watch?v=$id&list=RD$id&start_radio=1") == id,
    ) { "Mixlist params must not hide the video id" }
    check(
        YouTubeStreamResolver.videoIdOf("https://www.youtube.com/watch?list=RD$id&v=$id&pp=egW5IAg") == id,
    ) { "v= is found among other params" }
    check(YouTubeStreamResolver.videoIdOf("https://m.youtube.com/watch?v=$id&si=tracking") == id)
    check(YouTubeStreamResolver.videoIdOf("https://youtu.be/$id?si=abc&t=3") == id)
    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/shorts/$id") == id)
    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/embed/$id?rel=0") == id)
    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/live/$id") == id)
    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/v/$id") == id)

    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/playlist?list=RD$id") == null) {
        "Playlist without v= stays unrecognized (keeps the old fromUrl path)"
    }
    check(YouTubeStreamResolver.videoIdOf("https://www.youtube.com/watch?v=short") == null) {
        "A too-short token never matches the 11-char id pattern"
    }

    println("YOUTUBE_URL_CANONICALIZATION_OK")
}
