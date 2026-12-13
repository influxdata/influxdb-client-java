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

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ProtocolException;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

import com.influxdb.client.WriteApi.RetryOptions;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.Nullable;
import retrofit2.HttpException;
import retrofit2.Response;

/**
 * RetryConfiguration.
 *
 * @author Jakub Bednar (29/09/2020 14:19)
 */
public final class RetryAttempt {
    private static final Integer ABLE_TO_RETRY_ERROR = 429;
    private static final Integer INTERNAL_SERVER_ERROR = 500;

    /**
     * Error messages that InfluxDB reports with the HTTP 500 status code for errors that are permanent
     * or only informational. Retrying such a batch cannot succeed.
     */
    private static final List<String> NOT_RETRYABLE_ERROR_MESSAGES = Arrays.asList(
            "hinted handoff queue not empty",
            "partial write",
            "points beyond retention policy",
            "unable to parse");

    private static final Logger LOG = Logger.getLogger(AbstractWriteClient.class.getName());
    private static Supplier<Double> jitterRandomSupplier;
    private static Supplier<Double> retryRandomSupplier;

    private final Throwable throwable;
    private final int count;
    private final RetryOptions writeOptions;

    RetryAttempt(final Throwable throwable, final int count, final RetryOptions retryOptions) {
        this.throwable = throwable;
        this.count = count;
        this.writeOptions = retryOptions;
    }

    /**
     * Sets the specific jitter random supplier.
     * @param supplier the hook supplier to set, null allowed
     */
    public static void setJitterRandomSupplier(@Nullable final Supplier<Double> supplier) {
        jitterRandomSupplier = supplier;
    }

    /**
     * Sets the specific retry random supplier.
     * @param supplier the hook supplier to set, null allowed
     */
    public static void setRetryRandomSupplier(@Nullable final Supplier<Double> supplier) {
        retryRandomSupplier = supplier;
    }

    /**
     * Is this request retryable?
     *
     * @return true if its retryable otherwise false
     */
    boolean isRetry() {

        //
        // Max retries exceeded.
        //
        if (count > writeOptions.getMaxRetries()) {

            LOG.log(Level.WARNING, "Max write retries exceeded.", throwable);

            return false;
        }

        if (throwable instanceof HttpException) {

            HttpException he = (HttpException) throwable;

            //
            // Retry HTTP error codes >= 429
            //
            if (he.code() < ABLE_TO_RETRY_ERROR) {
                return false;
            }

            //
            // Retry HTTP 500 unless InfluxDB reports an error that is permanent or only informational
            //
            return he.code() != INTERNAL_SERVER_ERROR || !isNotRetryableError(he.response());
        }

        if (throwable instanceof IOException) {
            // Much of the code here is inspired
            // by that in okhttp3.internal.http.RetryAndFollowUpInterceptor.

            if (throwable instanceof ProtocolException) {
                return false;
            }

            if (throwable instanceof InterruptedIOException) {
                return throwable instanceof SocketTimeoutException;
            }

            if (throwable instanceof SSLHandshakeException) {
                if (throwable.getCause() instanceof CertificateException) {
                    return false;
                }
            }
            if (throwable instanceof SSLPeerUnverifiedException) {
                // e.g. a certificate pinning error.
                return false;
            }

            return true;
        }

        return false;
    }

    /**
     * Get current retry interval.
     *
     * @return retry interval to sleep
     */
    long getRetryInterval() {

        long retryInterval;

        String retryAfter = getRetryAfter();
        // from header
        if (retryAfter != null) {

            retryInterval = TimeUnit.MILLISECONDS.convert(Integer.parseInt(retryAfter), TimeUnit.SECONDS);
            return retryInterval + jitterDelay(writeOptions.getJitterInterval());
            // from default conf
        } else {

            long rangeStart = writeOptions.getRetryInterval();
            long rangeStop = (long) writeOptions.getRetryInterval() * this.writeOptions.getExponentialBase();

            int i = 1;
            while (i < count) {
                i++;
                rangeStart = rangeStop;
                rangeStop = rangeStop * writeOptions.getExponentialBase();
                if (rangeStop > writeOptions.getMaxRetryDelay()) {
                    break;
                }
            }

            if (rangeStop > writeOptions.getMaxRetryDelay()) {
                rangeStop = writeOptions.getMaxRetryDelay();
            }

            retryInterval = (long) (rangeStart + (rangeStop - rangeStart)
                    * (retryRandomSupplier != null ? retryRandomSupplier.get() : Math.random()));

            String msg = "The InfluxDB does not specify \"Retry-After\". Use the default retryInterval: {0}";
            LOG.log(Level.FINEST, msg, retryInterval);
            LOG.log(Level.FINEST, "retry interval in range: [" + rangeStart + "," + rangeStop + "]");
            return retryInterval;
        }
    }

    /**
     * @return current throwable
     */
    Throwable getThrowable() {
        return throwable;
    }

    /**
     * Does InfluxDB report a permanent or only informational error for the specified unsuccessful response?
     *
     * @param response unsuccessful response
     * @return true if the reported error message is not retryable otherwise false
     */
    private static boolean isNotRetryableError(@Nullable final Response<?> response) {

        if (response == null) {
            return false;
        }

        ResponseBody body = response.errorBody();
        if (body == null) {
            return false;
        }

        try {
            //
            // Only peek the body: it is read again to create the error event.
            //
            JsonElement json = JsonParser.parseString(body.source().peek().readUtf8());

            if (!json.isJsonObject()) {
                return false;
            }

            JsonObject jsonObject = json.getAsJsonObject();

            // InfluxDB 2.x reports the error in "message", InfluxDB 1.x in "error"
            return isNotRetryableMessage(jsonObject.get("message")) || isNotRetryableMessage(jsonObject.get("error"));

        } catch (Exception e) {
            LOG.log(Level.FINEST, "Can't parse the error message from the response.", e);
            return false;
        }
    }

    /**
     * @param element value of the property with the error message
     * @return true if the error message starts with one of the not retryable messages otherwise false
     */
    private static boolean isNotRetryableMessage(@Nullable final JsonElement element) {

        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            return false;
        }

        String message = element.getAsString().trim().toLowerCase(Locale.ROOT);

        return NOT_RETRYABLE_ERROR_MESSAGES.stream().anyMatch(message::startsWith);
    }

    @Nullable
    private String getRetryAfter() {
        if (throwable instanceof HttpException) {
            return ((HttpException) throwable).response().headers().get("Retry-After");
        }

        return null;
    }

    /**
     * @param jitterInterval batch flush jitter interval
     * @return randomized delay
     */
    static int jitterDelay(final int jitterInterval) {

        return (int) ((jitterRandomSupplier != null ? jitterRandomSupplier.get() : Math.random()) * jitterInterval);
    }
}
