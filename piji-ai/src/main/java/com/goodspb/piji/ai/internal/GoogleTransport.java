package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.RetryPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.util.Map;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.Okio;

/**
 * Sends the Google SDK's requests through the JDK client. The SDK only takes an OkHttp client, so this is an
 * interceptor that answers every request itself: OkHttp never opens a connection, and the retries, proxies and
 * error messages are the same as for the other providers.
 */
final class GoogleTransport implements Interceptor {

    private final HttpClient client;
    private final CancellationToken cancel;
    private final RetryPolicy retry;
    private final Map<String, String> headers;

    /**
     * Creates a transport.
     *
     * @param client the client to send with
     * @param cancel cancels the request and any wait before a retry
     * @param retry how failures before the response are retried
     * @param headers headers that replace the SDK's
     */
    GoogleTransport(HttpClient client, CancellationToken cancel, RetryPolicy retry, Map<String, String> headers) {
        this.client = client;
        this.cancel = cancel;
        this.retry = retry;
        this.headers = Map.copyOf(headers);
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        try {
            return convert(request, Retry.send(client, convert(request), cancel, GoogleRunner.NAME, retry));
        } catch (InterruptedException e) {
            var interrupted = new InterruptedIOException("Request was interrupted");
            interrupted.initCause(e);
            throw interrupted;
        }
    }

    private HttpRequest convert(Request request) throws IOException {
        var builder = HttpRequest.newBuilder(request.url().uri());
        request.headers().forEach(header -> builder.header(header.getFirst(), header.getSecond()));
        BodyPublisher publisher = BodyPublishers.noBody();
        RequestBody body = request.body();
        if (body != null) {
            MediaType contentType = body.contentType();
            if (contentType != null) {
                builder.setHeader("content-type", contentType.toString());
            }
            var buffer = new Buffer();
            body.writeTo(buffer);
            // Buffered, so that a retry can send it again.
            publisher = BodyPublishers.ofByteArray(buffer.readByteArray());
        }
        headers.forEach(builder::setHeader);
        return builder.method(request.method(), publisher).build();
    }

    private static Response convert(Request request, HttpResponse<InputStream> response) {
        var builder = new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(response.statusCode())
                .message("");
        response.headers().map().forEach((name, values) -> {
            // HTTP/2 pseudo-headers such as :status are not valid OkHttp header names.
            if (!name.startsWith(":")) {
                values.forEach(value -> builder.addHeader(name, value));
            }
        });
        return builder.body(ResponseBody.create(Okio.buffer(Okio.source(response.body())), null, -1)).build();
    }
}
