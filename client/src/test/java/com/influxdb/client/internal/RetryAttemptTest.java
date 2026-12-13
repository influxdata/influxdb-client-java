/*
 * The MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package com.influxdb.client.internal;

import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.ProtocolException;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateException;
import javax.annotation.Nonnull;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

import com.influxdb.client.WriteOptions;
import com.influxdb.exceptions.InfluxException;

import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.ResponseBody;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import retrofit2.HttpException;
import retrofit2.Response;

/**
 * @author Jakub Bednar (29/09/2020 11:21)
 */
class RetryAttemptTest {
    
    private final WriteOptions DEFAULT = WriteOptions.builder().build();

    @BeforeEach
    void before() {
        RetryAttempt.setRetryRandomSupplier(null);
        RetryAttempt.setJitterRandomSupplier(null);
    }

    @Test
    public void throwableType() {
        RetryAttempt retry = new RetryAttempt(new NullPointerException(""), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new ConnectException("Failed to connect to localhost/127.0.0.1:59368"), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isTrue();
        Assertions.assertThat(retry.getRetryInterval()).isGreaterThanOrEqualTo(5_000L);
        Assertions.assertThat(retry.getRetryInterval()).isLessThan(10_000L);

        retry = new RetryAttempt(new ProtocolException(), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();

        retry = new RetryAttempt(new InterruptedIOException(), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();

        retry = new RetryAttempt(new SocketTimeoutException(), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new SSLHandshakeException(""), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isTrue();

        SSLHandshakeException sslHandshakeException = new SSLHandshakeException("");
        sslHandshakeException.initCause(new CertificateException());
        retry = new RetryAttempt(sslHandshakeException, 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();

        retry = new RetryAttempt(new SSLPeerUnverifiedException(""), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();
    }

    @Test
    public void retryableHttpErrorCodes() {
        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(428)), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new HttpException(errorResponse(504)), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isTrue();
    }

    @Test
    public void notRetryableHttp500Errors() {

        // InfluxDB 1.x
        notRetryable(500, "{\"error\":\"hinted handoff queue not empty\"}");
        notRetryable(500, "{\"error\":\"partial write: field type conflict\\ndropped=1\"}");
        notRetryable(500, "{\"error\":\"partial write: points beyond retention policy 'autogen' dropped=1\"}");
        notRetryable(500, "{\"error\":\"points beyond retention policy dropped=1\"}");
        notRetryable(500, "{\"error\":\"unable to parse 'h2o,location=coyote_creek': missing fields\"}");

        // InfluxDB 2.x
        notRetryable(500, "{\"code\":\"internal error\",\"message\":\"hinted handoff queue not empty\"}");
        notRetryable(500, "{\"code\":\"internal error\",\"message\":\"partial write: field type conflict\"}");
        notRetryable(500, "{\"code\":\"internal error\",\"message\":\"unable to parse line protocol\"}");
    }

    @Test
    public void retryableHttp500Errors() {

        retryable(500, "{\"error\":\"internal server error\"}");
        retryable(500, "{\"code\":\"internal error\",\"message\":\"\"}");
        retryable(500, "{\"code\":\"internal error\"}");

        // not a JSON
        retryable(500, "error");
        retryable(500, "");
        retryable(500, "<html><body>500 Internal Server Error</body></html>");

        // the message is not the reported error
        retryable(500, "{\"message\":\"write quota exceeded for bucket 'partial write'\"}");
        retryable(500, "{\"code\":\"partial write\",\"message\":\"internal server error\"}");
        retryable(500, "{\"message\":{\"message\":\"partial write\"}}");
        retryable(500, "{\"errors\":[\"partial write\"]}");
    }

    @Test
    public void notRetryableErrorsAppliedOnlyToHttp500() {

        retryable(429, "{\"message\":\"write quota exceeded for bucket 'partial write'\"}", 10);
        retryable(502, "{\"error\":\"partial write: field type conflict\"}");
        retryable(503, "{\"error\":\"hinted handoff queue not empty\"}");
        retryable(504, "{\"error\":\"unable to parse 'h2o': missing fields\"}");

        // not retryable without the body filter
        notRetryable(400, "{\"error\":\"partial write: field type conflict\"}");
    }

    @Test
    public void errorBodyIsNotConsumed() {

        Response<Object> response = errorResponse(500, "{\"message\":\"partial write: field type conflict\"}");

        RetryAttempt retry = new RetryAttempt(new HttpException(response), 1, DEFAULT);
        Assertions.assertThat(retry.isRetry()).isFalse();

        // the body is used to create the error event
        Assertions.assertThat(new InfluxException(new HttpException(response)).getMessage())
                .isEqualTo("HTTP status code: 500; Message: partial write: field type conflict");
    }

    @Test
    public void maxRetries() {

        WriteOptions options = WriteOptions.builder().maxRetries(5).build();

        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, options);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 2, options);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 3, options);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 4, options);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 5, options);
        Assertions.assertThat(retry.isRetry()).isTrue();

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 6, options);
        Assertions.assertThat(retry.isRetry()).isFalse();
    }

    @Test
    public void headerHasPriority() {
        RetryAttempt.setRetryRandomSupplier(() -> 0D);
        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(429, 10)), 1, DEFAULT);

        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(10_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, DEFAULT);

        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(5_000L);
    }

    @Test
    public void exponentialBaseMin() {

        RetryAttempt.setRetryRandomSupplier(() -> 0D);
        WriteOptions options = WriteOptions.builder()
                .retryInterval(5_000)
                .exponentialBase(5)
                .maxRetryDelay(Integer.MAX_VALUE)
                .build();

        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(5_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 2, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(25_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 3, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(125_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 4, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(625_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 5, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(3_125_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 6, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(15_625_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429, 3)), 7, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(3_000L);
    }

    @Test
    public void exponentialBaseMax() {

        RetryAttempt.setRetryRandomSupplier(() -> 1D);
        WriteOptions options = WriteOptions.builder()
            .retryInterval(5_000)
            .exponentialBase(2)
            .maxRetryDelay(Integer.MAX_VALUE)
            .build();

        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(10_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 2, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(20_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 3, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(40_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 4, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(80_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 5, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(160_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 6, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(320_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429, 3)), 7, options);
        Assertions.assertThat(retry.getRetryInterval()).isEqualTo(3_000L);
    }

    @Test
    public void maxRetryDelay() {

        WriteOptions options = WriteOptions.builder().retryInterval(2_000).exponentialBase(2).maxRetryDelay(50_000).build();

        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(429)), 1, options);
        Assertions.assertThat(retry.getRetryInterval()).isGreaterThanOrEqualTo(2_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 2, options);
        Assertions.assertThat(retry.getRetryInterval()).isGreaterThanOrEqualTo(4_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 3, options);
        Assertions.assertThat(retry.getRetryInterval()).isGreaterThanOrEqualTo(8_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 4, options);
        Assertions.assertThat(retry.getRetryInterval()).isGreaterThanOrEqualTo(16_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 5, options);
        Assertions.assertThat(retry.getRetryInterval()).isGreaterThanOrEqualTo(32_000L);

        retry = new RetryAttempt(new HttpException(errorResponse(429)), 6, options);
        Assertions.assertThat(retry.getRetryInterval()).isLessThanOrEqualTo(50_000L);
    }

    @Test
    public void jitterRandomSupplier() {

        RetryAttempt.setJitterRandomSupplier(() -> 123D);
        Assertions.assertThat(RetryAttempt.jitterDelay(2)).isEqualTo(246);
        RetryAttempt.setJitterRandomSupplier(null);
    }

    private void notRetryable(final int httpErrorCode, final String body) {

        RetryAttempt retry = new RetryAttempt(new HttpException(errorResponse(httpErrorCode, body)), 1, DEFAULT);

        Assertions.assertThat(retry.isRetry())
                .as("HTTP %d: %s", httpErrorCode, body)
                .isFalse();
    }

    private void retryable(final int httpErrorCode, final String body) {
        retryable(httpErrorCode, body, null);
    }

    private void retryable(final int httpErrorCode, final String body, final Integer retryAfter) {

        Response<Object> response = errorResponse(httpErrorCode, body, retryAfter);
        RetryAttempt retry = new RetryAttempt(new HttpException(response), 1, DEFAULT);

        Assertions.assertThat(retry.isRetry())
                .as("HTTP %d: %s", httpErrorCode, body)
                .isTrue();
    }

    @Nonnull
    private Response<Object> errorResponse(final int httpErrorCode) {
        return errorResponse(httpErrorCode, (Integer) null);
    }

    @Nonnull
    private Response<Object> errorResponse(final int httpErrorCode, final String body) {
        return errorResponse(httpErrorCode, body, null);
    }

    @Nonnull
    private Response<Object> errorResponse(final Integer httpErrorCode, final Integer retryAfter) {
        return errorResponse(httpErrorCode, "error", retryAfter);
    }

    @Nonnull
    private Response<Object> errorResponse(final int httpErrorCode, final String body, final Integer retryAfter) {

        okhttp3.Response.Builder builder = new okhttp3.Response.Builder() //
                .code(httpErrorCode)
                .message("Response.error()")
                .protocol(Protocol.HTTP_1_1)
                .request(new Request.Builder().url("http://localhost/").build());

        ResponseBody responseBody = ResponseBody.create(body, MediaType.parse("application/json"));

        if (retryAfter != null) {
            builder.addHeader("Retry-After", retryAfter.toString());
        }

        return Response.error(responseBody, builder.build());
    }
}
