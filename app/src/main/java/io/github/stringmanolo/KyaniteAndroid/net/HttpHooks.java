package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.IOException;

/**
 * What the intercepting proxy asks the rest of the app while it carries HTTP. All methods may be called from many connection
 * threads at once.
 */
public interface HttpHooks {
    int BODY_NONE = 0;   // let it pass, do not read it
    int BODY_LOOK = 1;   // copy it while it passes (for logs); nothing can be changed or blocked by its content
    int BODY_EDIT = 2;   // hold it until it is complete (up to the size limit) so it can be looked at, changed or blocked

    /**
     * Called with the request line and headers only, before anything is sent: will the response body be read? If so the
     * proxy asks the server for an encoding it can undo (so the body is readable), at the price of changing Accept-Encoding.
     */
    boolean wantReadableResponse(HttpExchange x);

    /** Called with the request line and headers only; say how much of the request body is wanted. */
    int wantRequestBody(HttpExchange x);

    /** Called with the response status and headers only; say how much of the response body is wanted. */
    int wantResponseBody(HttpExchange x);

    /** The request is complete up to what [wantRequestBody] asked. Change it, or set [HttpExchange.blocked]. */
    void onRequest(HttpExchange x) throws IOException;

    /** The response is complete up to what [wantResponseBody] asked. Change it, or set [HttpExchange.blocked]. */
    void onResponse(HttpExchange x) throws IOException;

    /** The exchange is over (also when it was blocked or failed: [error] says why, or is null). */
    void onDone(HttpExchange x, String error);

    /** Something that is not HTTP (or no longer is: after a WebSocket upgrade) went through; [fromClient] gives the direction. */
    void onStream(ConnInfo conn, boolean fromClient, byte[] data, int len);

    /** The connection could not be intercepted or carried (a TLS error, an unreachable server...). */
    void onConnectionError(ConnInfo conn, String error);
}
