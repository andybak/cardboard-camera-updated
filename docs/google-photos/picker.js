'use strict';

const scope = 'https://www.googleapis.com/auth/photospicker.mediaitems.readonly';
const api = 'https://photospicker.googleapis.com/v1';
const status = document.getElementById('status');
const signIn = document.getElementById('sign-in');
const choose = document.getElementById('choose');
const open = document.getElementById('open');
const website = document.getElementById('website');
const request = new URLSearchParams(location.hash.slice(1));
const state = request.get('state');
const publicKey = request.get('publicKey');
const authorizeOnly = request.get('mode') === 'authorize';
history.replaceState(null, '', location.pathname);

function bytes(encoded) {
  return Uint8Array.from(atob(encoded.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
}

function base64url(value) {
  return btoa(String.fromCharCode(...new Uint8Array(value))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function retry(message) {
  status.textContent = message;
  signIn.hidden = false;
  choose.hidden = true;
}

async function requestPhotos(path, token, method = 'GET', body) {
  const response = await fetch(api + path, {
    method,
    headers: { Authorization: `Bearer ${token}`, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(15000),
    redirect: 'error'
  });
  if (!response.ok) throw new Error('Google Photos request failed');
  return method === 'DELETE' ? null : response.json();
}

function seconds(value, fallback) {
  return /^\d+(\.\d+)?s$/.test(value ?? '') ? Number(value.slice(0, -1)) : fallback;
}

async function awaitSelection(session, token) {
  const end = Date.now() + 1000 * Math.min(900, seconds(session.pollingConfig?.timeoutIn, 600));
  let current = session;
  while (!current.mediaItemsSet) {
    const delay = Math.max(1, seconds(current.pollingConfig?.pollInterval, 3)) * 1000;
    if (Date.now() + delay > end) throw new Error('Picker session timed out');
    await new Promise(resolve => setTimeout(resolve, delay));
    current = await requestPhotos('/sessions/' + encodeURIComponent(session.id), token);
  }
  const items = await requestPhotos('/mediaItems?' + new URLSearchParams({sessionId: session.id}), token);
  return items.mediaItems?.[0]?.mediaFile;
}

async function makeAppLink(selection) {
  const wrappingKey = await crypto.subtle.importKey('spki', bytes(publicKey),
    { name: 'RSA-OAEP', hash: 'SHA-256' }, false, ['wrapKey']);
  const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt']);
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const encode = new TextEncoder();
  const [wrapped, encrypted] = await Promise.all([
    crypto.subtle.wrapKey('raw', key, wrappingKey, 'RSA-OAEP'),
    crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: encode.encode(state) }, key,
      encode.encode(JSON.stringify(selection)))
  ]);
  const params = new URLSearchParams({
    state, key: base64url(wrapped), iv: base64url(iv), data: base64url(encrypted)
  });
  return `intent://google-photos?${params}#Intent;scheme=cardboard-camera;package=org.ixxyxr.sweepcamera;end`;
}

async function selectPhoto(token) {
  let session;
  try {
    session = await requestPhotos('/sessions', token, 'POST', { pickingConfig: { maxItemCount: '1' } });
    const picker = new URL(session.pickerUri);
    if (picker.origin !== 'https://photos.google.com') throw new Error('Invalid picker address');
    picker.pathname = picker.pathname.replace(/\/$/, '') + '/autoclose';
    choose.href = picker.href;
    choose.hidden = false;
    status.textContent = 'Choose a panorama in Google Photos, then return to this tab.';
    const selected = await awaitSelection(session, token);
    choose.hidden = true;
    if (selected?.mimeType !== 'image/jpeg' || !selected.baseUrl) {
      throw new Error('Choose a JPEG panorama.');
    }
    open.href = await makeAppLink({ token, session: session.id, baseUrl: selected.baseUrl });
    open.hidden = false;
    status.textContent = 'Your panorama is ready to open.';
  } catch (unavailable) {
    retry(unavailable.message === 'Choose a JPEG panorama.'
      ? unavailable.message : 'Could not finish choosing a photo. Try again.');
    if (session?.id) requestPhotos('/sessions/' + encodeURIComponent(session.id), token, 'DELETE').catch(() => {});
  }
}

async function returnAuthorization(response) {
  try {
    const expiresIn = Number(response.expires_in);
    if (!Number.isFinite(expiresIn) || expiresIn <= 30) throw new Error('Invalid authorization lifetime');
    open.href = await makeAppLink({ token: response.access_token, expiresIn });
    open.textContent = 'Continue to Google Photos';
    open.hidden = false;
    status.textContent = 'Google Photos is connected.';
  } catch {
    retry('Could not connect Google Photos. Try again.');
  }
}

if (!state?.match(/^[\w-]{43}$/) || !publicKey?.match(/^[\w-]{380,420}$/)) {
  status.textContent = 'Start from Cloud photos in Cardboard Camera.';
} else if (!googlePhotosClientId || !window.google?.accounts?.oauth2 || !crypto.subtle) {
  status.textContent = 'Direct sign-in is unavailable. You can download a panorama from Google Photos and open it from the gallery.';
  website.hidden = false;
} else {
  const oauth = google.accounts.oauth2.initTokenClient({
    client_id: googlePhotosClientId,
    scope,
    prompt: '',
    include_granted_scopes: false,
    callback: response => {
      if (!response.access_token || !google.accounts.oauth2.hasGrantedAllScopes(response, scope)) {
        retry('Google Photos access was not granted.');
        return;
      }
      if (authorizeOnly) {
        returnAuthorization(response);
      } else {
        status.textContent = 'Opening Google Photos…';
        selectPhoto(response.access_token);
      }
    },
    error_callback: () => retry('Google sign-in did not finish. Try again.')
  });
  status.textContent = 'Choose one panorama from your Google Photos library.';
  signIn.hidden = false;
  signIn.addEventListener('click', () => {
    signIn.hidden = true;
    oauth.requestAccessToken();
  });
}
