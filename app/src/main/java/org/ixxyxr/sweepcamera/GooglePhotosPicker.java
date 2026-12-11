package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;

final class GooglePhotosPicker {
    static final String TAG = "GooglePhotosPicker";
    private static final String PAGE = "https://andybak.github.io/cardboard-camera-updated/google-photos/?v=3";
    private static final String API = "https://photospicker.googleapis.com/v1";
    private static final int URL_SAFE = Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;
    private static final long REQUEST_AGE = 20 * 60 * 1000;
    private static final long MAX_PHOTO_BYTES = 128L * 1024 * 1024;

    private record SignIn(String state, KeyPair keys, long expires) {}
    record Authorization(String token, long expires) {}
    record Session(String id, Uri picker, JSONObject polling, Authorization authorization) {}
    static final class AuthorizationExpired extends IOException {}

    private static SignIn pending;
    private static volatile Authorization authorization;

    static boolean hasAndroidCloudPicker(Context context) {
        PackageManager packages = context.getPackageManager();
        try {
            return packages.getApplicationInfo("com.google.android.gms", 0).enabled
                    && packages.resolveContentProvider("com.google.android.apps.photos.cloudpicker", 0) != null;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    static Uri start() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        String state = Base64.encodeToString(nonce, URL_SAFE);
        synchronized (GooglePhotosPicker.class) {
            pending = new SignIn(state, keys, SystemClock.elapsedRealtime() + REQUEST_AGE);
        }
        String publicKey = Base64.encodeToString(keys.getPublic().getEncoded(), URL_SAFE);
        return Uri.parse(PAGE).buildUpon()
                .encodedFragment("mode=authorize&state=" + state + "&publicKey=" + publicKey).build();
    }

    static boolean isReturn(Uri uri) {
        return uri != null && "cardboard-camera".equals(uri.getScheme()) && "google-photos".equals(uri.getAuthority());
    }

    static Authorization currentAuthorization() {
        Authorization current = authorization;
        return current != null && SystemClock.elapsedRealtime() < current.expires() ? current : null;
    }

    static Authorization authorize(Uri response) throws GeneralSecurityException, IOException, JSONException {
        String state = field(response, "state", 64);
        SignIn signIn;
        synchronized (GooglePhotosPicker.class) {
            signIn = pending;
            if (signIn == null || SystemClock.elapsedRealtime() > signIn.expires()
                    || !MessageDigest.isEqual(state.getBytes(StandardCharsets.US_ASCII),
                            signIn.state().getBytes(StandardCharsets.US_ASCII))) {
                Log.w(TAG, "Selection has no matching pending request");
                throw new IOException("Google Photos selection has expired. Open Cloud photos to try again.");
            }
        }

        Cipher unwrap = Cipher.getInstance("RSA/ECB/OAEPPadding");
        unwrap.init(Cipher.DECRYPT_MODE, signIn.keys().getPrivate(),
                new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] secret = unwrap.doFinal(Base64.decode(field(response, "key", 400), URL_SAFE));
        byte[] iv = Base64.decode(field(response, "iv", 32), URL_SAFE);
        if (secret.length != 32 || iv.length != 12) throw new IOException("Invalid Google Photos selection.");
        Cipher decrypt = Cipher.getInstance("AES/GCM/NoPadding");
        decrypt.init(Cipher.DECRYPT_MODE, new SecretKeySpec(secret, "AES"), new GCMParameterSpec(128, iv));
        decrypt.updateAAD(state.getBytes(StandardCharsets.US_ASCII));
        var credentials = new JSONObject(new String(decrypt.doFinal(Base64.decode(field(response, "data", 8192), URL_SAFE)),
                StandardCharsets.UTF_8));
        String token = credentials.getString("token");
        long lifetime = Math.min(3600, credentials.getLong("expiresIn"));
        if (lifetime <= 30 || !token.matches("[A-Za-z0-9._~+/=-]{1,4096}")) {
            throw new IOException("Invalid Google Photos authorization.");
        }
        synchronized (GooglePhotosPicker.class) {
            if (pending != signIn) throw new IOException("Google Photos selection has already been used.");
            pending = null;
            authorization = new Authorization(token, SystemClock.elapsedRealtime() + (lifetime - 30) * 1000);
            return authorization;
        }
    }

    private static String field(Uri response, String name, int limit) throws IOException {
        String value = response.getQueryParameter(name);
        if (value == null || value.isEmpty() || value.length() > limit) throw new IOException("Invalid Google Photos response.");
        return value;
    }

    static Session createSession(Authorization credentials) throws IOException, JSONException {
        JSONObject config = new JSONObject().put("pickingConfig", new JSONObject().put("maxItemCount", "1"));
        JSONObject created = request("/sessions", credentials, config);
        String id = created.getString("id");
        if (id.isEmpty() || id.length() > 256 || id.equals(".") || id.equals("..")) {
            throw new IOException("Invalid Google Photos session.");
        }
        URI picker = URI.create(created.getString("pickerUri"));
        if (!"https".equals(picker.getScheme()) || !"photos.google.com".equals(picker.getRawAuthority())
                || picker.getRawFragment() != null) throw new IOException("Invalid Google Photos picker address.");
        Uri uri = Uri.parse(picker.toString()).buildUpon().appendPath("autoclose").build();
        Log.d(TAG, "Created Google Photos picking session");
        return new Session(id, uri, created.optJSONObject("pollingConfig"), credentials);
    }

    static Uri awaitSelection(Context context, Session session) throws IOException, JSONException, InterruptedException {
        JSONObject config = session.polling();
        long stop = SystemClock.elapsedRealtime() + duration(config, "timeoutIn", 600_000);
        String id = Uri.encode(session.id());
        while (true) {
            long delay = Math.max(1000, duration(config, "pollInterval", 3000));
            if (SystemClock.elapsedRealtime() + delay > stop) throw new IOException("Google Photos picker timed out.");
            Thread.sleep(delay);
            JSONObject current = request("/sessions/" + id, session.authorization(), null);
            if (current.optBoolean("mediaItemsSet")) break;
            config = current.optJSONObject("pollingConfig");
            stop = Math.min(stop, SystemClock.elapsedRealtime() + duration(config, "timeoutIn", 600_000));
        }
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        var items = request("/mediaItems?sessionId=" + id, session.authorization(), null).optJSONArray("mediaItems");
        JSONObject item = items == null ? null : items.optJSONObject(0);
        JSONObject media = item == null ? null : item.optJSONObject("mediaFile");
        if (media == null || !"image/jpeg".equals(media.optString("mimeType"))) {
            throw new IOException("Choose a JPEG panorama in Google Photos.");
        }
        Log.d(TAG, "Google Photos confirmed selection");
        return download(context, session.authorization().token(), media.getString("baseUrl"));
    }

    private static long duration(JSONObject config, String field, long fallback) {
        String value = config == null ? "" : config.optString(field);
        if (!value.matches("[0-9]+(\\.[0-9]+)?s")) return fallback;
        return (long) Math.min(900_000, 1000 * Double.parseDouble(value.substring(0, value.length() - 1)));
    }

    private static JSONObject request(String path, Authorization credentials, JSONObject body) throws IOException, JSONException {
        var connection = connect(new URL(API + path), credentials.token());
        try {
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                try (var output = connection.getOutputStream()) {
                    output.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = connection.getResponseCode();
            if (code == 401) {
                synchronized (GooglePhotosPicker.class) {
                    if (authorization == credentials) authorization = null;
                }
                throw new AuthorizationExpired();
            }
            if (code != 200) {
                Log.w(TAG, "Google Photos Picker API returned HTTP " + code);
                throw new IOException("Google Photos picker request failed.");
            }
            try (var input = connection.getInputStream(); var result = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                for (int length; (length = input.read(buffer)) != -1;) {
                    if (result.size() + length > 256 * 1024) throw new IOException("Google Photos response is too large.");
                    result.write(buffer, 0, length);
                }
                return new JSONObject(new String(result.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static Uri download(Context context, String token, String baseUrl) throws IOException {
        URL source = mediaDownloadUrl(baseUrl);
        String id = UUID.randomUUID().toString();
        var folder = context.getCacheDir().toPath().resolve(PickedPanoramaProvider.FOLDER);
        Files.createDirectories(folder);
        var photo = folder.resolve(id);
        try {
            HttpsURLConnection connection = connect(source, token);
            try {
                int code = connection.getResponseCode();
                if (code != 200) {
                    Log.w(TAG, "Google Photos media download returned HTTP " + code);
                    throw new IOException("Google Photos could not download this image.");
                }
                if (connection.getContentLengthLong() > MAX_PHOTO_BYTES) {
                    throw new IOException("This panorama is too large to open.");
                }
                try (var input = connection.getInputStream(); var output = Files.newOutputStream(photo)) {
                    byte[] buffer = new byte[64 * 1024];
                    long written = 0;
                    for (int length; (length = input.read(buffer)) != -1;) {
                        written += length;
                        if (written > MAX_PHOTO_BYTES) throw new IOException("This panorama is too large to open.");
                        output.write(buffer, 0, length);
                    }
                }
            } finally {
                connection.disconnect();
            }
            Uri uri = PickedPanoramaProvider.uri(id);
            try (var input = PanoramaPhoto.open(context, uri)) {
                var bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeStream(input, null, bounds);
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || !"image/jpeg".equals(bounds.outMimeType)) {
                    Log.w(TAG, "Downloaded data is not a readable JPEG");
                    throw new IOException("Google Photos did not return a readable JPEG.");
                }
            }
            Log.d(TAG, "Downloaded selected JPEG");
            return uri;
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(photo);
            throw failure;
        }
    }

    private static URL mediaDownloadUrl(String baseUrl) throws IOException {
        URI media = URI.create(baseUrl);
        String host = media.getHost();
        if (!"https".equals(media.getScheme()) || host == null || !host.matches("lh[0-9]+\\.googleusercontent\\.com")) {
            Log.w(TAG, "Rejected Google Photos media origin: " + host);
            throw new IOException("Invalid Google Photos download.");
        }
        if ((media.getPort() != -1 && media.getPort() != 443) || media.getRawUserInfo() != null
                || media.getRawFragment() != null || media.getRawPath().length() <= 1) {
            Log.w(TAG, "Rejected Google Photos media URL structure");
            throw new IOException("Invalid Google Photos download.");
        }
        // The Picker issues opaque image paths. Apply the download suffix before any query.
        int queryStart = baseUrl.indexOf('?');
        String download = queryStart < 0 ? baseUrl + "=d"
                : baseUrl.substring(0, queryStart) + "=d" + baseUrl.substring(queryStart);
        return new URL(download);
    }

    private static HttpsURLConnection connect(URL url, String token) throws IOException {
        var connection = (HttpsURLConnection) url.openConnection();
        connection.setConnectTimeout(12_000);
        connection.setReadTimeout(20_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        return connection;
    }

    static void deleteSession(Session session) {
        try {
            var connection = connect(new URL(API + "/sessions/" + Uri.encode(session.id())), session.authorization().token());
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(2500);
            try {
                connection.setRequestMethod("DELETE");
                connection.getResponseCode();
            } finally {
                connection.disconnect();
            }
        } catch (IOException unavailable) {
            // Google expires unused picker sessions.
        }
    }
}
