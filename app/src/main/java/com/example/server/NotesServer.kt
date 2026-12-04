package com.example.server

import android.content.Context

/**
 * The notes view's own server: the same pages and API as the library in the browser, but listening on this
 * tablet only (127.0.0.1), started in-process in a moment, with no notification and nothing on the network.
 * It stays up while the app runs, so the notes view opens again at once.
 */
object NotesServer {
    @Volatile private var http: MiniHttpServer? = null

    /** The port to load the notes view from. */
    @Synchronized fun port(context: Context): Int {
        http?.let { return it.port }
        val api = LibraryApi(context.applicationContext) { false }   // no PIN sign-in here: only the app's own token
        val server = MiniHttpServer(api::handle)
        // A fixed port where possible, so what the page remembers (columns, open books) stays between starts.
        server.start(listOf(47613, 47623, 47633, 0), host = "127.0.0.1")
        http = server
        return server.port
    }
}
