package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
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
    private static final String PAGE = "https://andybak.github.io/cardboard-camera-updated/google-photos/";
    private static final int URL_SAFE = Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;
    private static final long REQUEST_AGE = 20 * 60 * 1000;
    private static final long MAX_PHOTO_BYTES = 128L * 1024 * 1024;

    private record SignIn(String state, KeyPair keys, long expires) {}
    private static SignIn pending;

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
        return Uri.parse(PAGE).buildUpon().encodedFragment("state=" + state + "&publicKey=" + publicKey).build();
    }

    static boolean isReturn(Uri uri) {
        return uri != null && "cardboard-camera".equals(uri.getScheme()) && "google-photos".equals(uri.getAuthority());
    }

    static Uri finish(Context context, Uri response) throws GeneralSecurityException, IOException, JSONException {
        String state = field(response, "state", 64);
        SignIn signIn;
        synchronized (GooglePhotosPicker.class) {
            signIn = pending;
            if (signIn == null || SystemClock.elapsedRealtime() > signIn.expires()
                    || !MessageDigest.isEqual(state.getBytes(StandardCharsets.US_ASCII),
                            signIn.state().getBytes(StandardCharsets.US_ASCII))) {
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
        var selected = new JSONObject(new String(decrypt.doFinal(Base64.decode(field(response, "data", 8192), URL_SAFE)),
                StandardCharsets.UTF_8));
        synchronized (GooglePhotosPicker.class) {
            if (pending != signIn) throw new IOException("Google Photos selection has already been used.");
            pending = null;
        }
        return download(context, selected);
    }

    private static String field(Uri response, String name, int limit) throws IOException {
        String value = response.getQueryParameter(name);
        if (value == null || value.isEmpty() || value.length() > limit) throw new IOException("Invalid Google Photos response.");
        return value;
    }

    private static Uri download(Context context, JSONObject selected) throws IOException, JSONException {
        String token = selected.getString("token");
        String session = selected.getString("session");
        URL source = new URL(selected.getString("baseUrl") + "=d");
        if (!"https".equals(source.getProtocol()) || !source.getHost().matches("lh[0-9]+\\.googleusercontent\\.com")
                || source.getPort() != -1 || source.getUserInfo() != null || source.getQuery() != null
                || source.getRef() != null || !source.getPath().startsWith("/p/")
                || !session.matches("[A-Za-z0-9_-]{1,256}") || !token.matches("[A-Za-z0-9._~+/=-]{1,4096}")) {
            throw new IOException("Invalid Google Photos download.");
        }

        String id = UUID.randomUUID().toString();
        var folder = context.getCacheDir().toPath().resolve(PickedPanoramaProvider.FOLDER);
        Files.createDirectories(folder);
        var photo = folder.resolve(id);
        try {
            HttpsURLConnection connection = connect(source, token);
            try {
                if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_PHOTO_BYTES) {
                    throw new IOException("Google Photos could not download this image.");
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
            try {
                PanoramaPhoto.read(PanoramaPhoto.open(context, uri));
            } catch (IOException invalid) {
                if (!PanoramaPhoto.isNothingSweep(context, uri)) throw new IOException("Choose a panorama JPEG.", invalid);
            }
            return uri;
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(photo);
            throw failure;
        } finally {
            deleteSession(session, token);
        }
    }

    private static HttpsURLConnection connect(URL url, String token) throws IOException {
        var connection = (HttpsURLConnection) url.openConnection();
        connection.setConnectTimeout(12_000);
        connection.setReadTimeout(20_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        return connection;
    }

    private static void deleteSession(String session, String token) {
        try {
            var connection = connect(new URL("https://photospicker.googleapis.com/v1/sessions/" + session), token);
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
