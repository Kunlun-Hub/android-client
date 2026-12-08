package io.netbird.client.tool;

import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Uploads a debug bundle zip to a configured Cloink debug upload service.
 *
 * <p>The pinned Go core uploads to the management server derived from the
 * active profile. This class is only used when a build sets
 * {@code CLOINK_DEBUG_UPLOAD_URL}, for deployments where the upload service is
 * separate from the management server. The protocol matches the core's
 * {@code client/internal/debug/upload.go}: a GET returns a presigned PUT URL
 * and key, and the zip is then uploaded byte for byte.
 */
final class DebugBundleUploader {

    private static final String LOGTAG = "DebugBundleUploader";
    private static final String CLIENT_HEADER = "x-nb-client";
    private static final String CLIENT_HEADER_VALUE = "netbird";
    private static final int TIMEOUT_MS = 120_000;
    private static final long MAX_BUNDLE_BYTES = 50L * 1024 * 1024;

    private DebugBundleUploader() {
    }

    static String upload(String serviceUrl, String managementUrl, String filePath) throws Exception {
        File file = new File(filePath);
        if (!file.isFile()) {
            throw new IllegalArgumentException("Debug bundle is missing: " + filePath);
        }
        if (file.length() > MAX_BUNDLE_BYTES) {
            throw new IllegalArgumentException("Debug bundle exceeds the upload size limit");
        }
        requireHttps("upload service URL", serviceUrl);

        String id = sha256Hex(managementUrl);
        String separator = serviceUrl.contains("?") ? "&" : "?";
        String requestUrl = serviceUrl + separator + "id="
                + URLEncoder.encode(id, StandardCharsets.UTF_8.name());

        HttpURLConnection get = (HttpURLConnection) new URL(requestUrl).openConnection();
        get.setConnectTimeout(TIMEOUT_MS);
        get.setReadTimeout(TIMEOUT_MS);
        get.setRequestMethod("GET");
        get.setRequestProperty(CLIENT_HEADER, CLIENT_HEADER_VALUE);
        get.setRequestProperty("Accept", "application/json");
        try {
            int status = get.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("Upload service returned HTTP " + status);
            }
            String body = readBody(get.getInputStream());
            JSONObject response = new JSONObject(body);
            String uploadUrl = response.getString("url");
            String key = response.getString("key");
            requireHttps("upload URL from service", uploadUrl);
            putFile(uploadUrl, file);
            return key;
        } finally {
            get.disconnect();
        }
    }

    private static void putFile(String uploadUrl, File file) throws Exception {
        HttpURLConnection put = (HttpURLConnection) new URL(uploadUrl).openConnection();
        put.setConnectTimeout(TIMEOUT_MS);
        put.setReadTimeout(TIMEOUT_MS);
        put.setRequestMethod("PUT");
        put.setDoOutput(true);
        put.setFixedLengthStreamingMode(file.length());
        put.setRequestProperty("Content-Type", "application/octet-stream");
        try (InputStream input = new FileInputStream(file);
             OutputStream output = put.getOutputStream()) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
        }
        try {
            int status = put.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("Upload failed with HTTP " + status);
            }
        } finally {
            put.disconnect();
        }
    }

    private static String readBody(InputStream input) throws Exception {
        try (InputStream stream = input) {
            byte[] buffer = new byte[8192];
            StringBuilder body = new StringBuilder();
            int read;
            while ((read = stream.read(buffer)) != -1) {
                body.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
            return body.toString();
        }
    }

    private static void requireHttps(String what, String value) {
        try {
            URL parsed = new URL(value);
            if (!"https".equalsIgnoreCase(parsed.getProtocol())) {
                throw new IllegalArgumentException(what + " must use https");
            }
        } catch (Exception e) {
            Log.w(LOGTAG, "Rejecting " + what, e);
            throw new IllegalArgumentException(what + " is not a valid https URL", e);
        }
    }

    private static String sha256Hex(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            hex.append(String.format(Locale.ROOT, "%02x", b));
        }
        return hex.toString();
    }
}
