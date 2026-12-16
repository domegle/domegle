/*
 * Domegle front end.
 *
 * The Python node handles discovery and pairing over iroh and pushes us a
 * `matched` event with a role. From there this file runs a plain WebRTC
 * negotiation, tunnelling SDP and ICE through the node's iroh stream:
 *
 *   page  --ws-->  node  --iroh-->  node  --ws-->  page
 *
 * Media and (once open) chat then flow peer-to-peer over WebRTC. If the data
 * channel never opens, chat falls back to the iroh stream, which is already
 * NAT-traversed, so text always works even when WebRTC cannot connect.
 */

'use strict';

const params = new URLSearchParams(location.search);
const IPC_URL = `ws://${location.hostname}:${params.get('port')}/ipc?token=${encodeURIComponent(params.get('token') || '')}`;

// Temporary public test source. Replace this repository with the public
// Domegle desktop releases repository when that release feed is ready.
const DESKTOP_RELEASES_API_URL = 'https://api.github.com/repos/domegle/domegle/releases';
const DESKTOP_RELEASE_TAG_PREFIX = 'domegle-desktop-';

const el = (id) => document.getElementById(id);
const ui = {
  dot: document.querySelector('.dot'),
  backendTag: el('backendTag'),
  peerCount: el('peerCount'),
  nodeId: el('nodeId'),
  remoteVideo: el('remoteVideo'),
  localVideo: el('localVideo'),
  overlay: el('remoteOverlay'),
  overlayTitle: el('overlayTitle'),
  overlaySub: el('overlaySub'),
  spinner: el('spinner'),
  connBadge: el('connBadge'),
  startBtn: el('startBtn'),
  nextBtn: el('nextBtn'),
  stopBtn: el('stopBtn'),
  micBtn: el('micBtn'),
  camBtn: el('camBtn'),
  messages: el('messages'),
  typing: el('typing'),
  composer: el('composer'),
  input: el('input'),
  emojiToggle: el('emojiToggle'),
  emojiPicker: el('emojiPicker'),
  sendBtn: el('sendBtn'),
  peerName: el('peerName'),
  peerId: el('peerId'),
  settings: el('settings'),
  settingsBtn: el('settingsBtn'),
  donate: el('donate'),
  donateBtn: el('donateBtn'),
  releaseDialog: el('releaseDialog'),
  notificationsBtn: el('notificationsBtn'),
  releaseBadge: el('releaseBadge'),
  releaseStatus: el('releaseStatus'),
  releaseList: el('releaseList'),
  checkForUpdatesBtn: el('checkForUpdatesBtn'),
  nickInput: el('nickInput'),
  ticketOut: el('ticketOut'),
  copyTicket: el('copyTicket'),
  seedInput: el('seedInput'),
  addSeed: el('addSeed'),
  log: el('log'),
  localPlaceholder: el('localPlaceholder'),
};

const state = {
  ws: null,
  status: 'idle',
  iceServers: [{ urls: ['stun:stun.l.google.com:19302'] }],
  peer: null,
  initiator: false,
  pc: null,
  dc: null,
  localStream: null,
  pendingIce: [],
  haveRemoteDescription: false,
  makingOffer: false,
  micOn: true,
  camOn: true,
  typingSentAt: 0,
  typingTimer: null,
  releaseStateLoaded: false,
  releaseAutoCheckStarted: false,
  releaseCheckCompleted: false,
  releaseCheckPromise: null,
  desktopReleases: [],
  latestDesktopReleaseTag: '',
  lastSeenDesktopReleaseTag: '',
};

//  ipc  

function connectIpc() {
  const ws = new WebSocket(IPC_URL);
  state.ws = ws;
  ws.onopen = () => {
    setDot('online');
    send({ c: 'hello' });
  };
  ws.onclose = () => {
    setDot('');
    ui.backendTag.textContent = 'offline';
    systemMessage('Lost the connection to the local node.');
  };
  ws.onmessage = (event) => {
    let msg;
    try {
      msg = JSON.parse(event.data);
    } catch (err) {
      return;
    }
    handleEvent(msg);
  };
}

function send(msg) {
  if (state.ws && state.ws.readyState === WebSocket.OPEN) {
    state.ws.send(JSON.stringify(msg));
  }
}

function handleEvent(msg) {
  switch (msg.e) {
    case 'state':
      applyState(msg);
      break;
    case 'peers':
      ui.peerCount.textContent = msg.count;
      break;
    case 'matched':
      onMatched(msg);
      break;
    case 'signal':
      onSignal(msg.data);
      break;
    case 'chat':
      addMessage(msg.text, 'them', msg.via === 'iroh' ? 'iroh' : '');
      break;
    case 'typing':
      ui.typing.hidden = !msg.on;
      break;
    case 'ended':
      onEnded(msg.reason);
      break;
    case 'log':
      appendLog(msg.text, msg.level);
      break;
    default:
      break;
  }
}

function applyState(msg) {
  state.status = msg.status;
  if (Array.isArray(msg.ice_servers) && msg.ice_servers.length) {
    state.iceServers = msg.ice_servers;
  }
  ui.peerCount.textContent = msg.peers;
  ui.nodeId.textContent = msg.short_id || '--------';
  ui.backendTag.textContent = `online`;
  ui.ticketOut.value = msg.ticket || '';
  if (document.activeElement !== ui.nickInput) ui.nickInput.value = msg.nickname || '';
  state.lastSeenDesktopReleaseTag = msg.last_seen_desktop_windows_release || '';
  state.releaseStateLoaded = true;
  setDot(msg.status === 'matched' ? 'busy' : msg.status === 'searching' ? 'online' : 'online');
  refreshControls();
  updateReleaseBadge();
  if (!state.releaseAutoCheckStarted) {
    state.releaseAutoCheckStarted = true;
    checkDesktopReleases({ manual: false });
  } else if (ui.releaseDialog.open && state.latestDesktopReleaseTag) {
    acknowledgeDesktopRelease(state.latestDesktopReleaseTag);
  }
}

function safeHttpsUrl(value) {
  try {
    const url = new URL(value);
    return url.protocol === 'https:' ? url.href : '';
  } catch (_) {
    return '';
  }
}

function updateReleaseBadge() {
  const unread = Boolean(
    state.latestDesktopReleaseTag &&
    state.latestDesktopReleaseTag !== state.lastSeenDesktopReleaseTag
  );
  ui.releaseBadge.hidden = !unread;
  ui.notificationsBtn.setAttribute('aria-label', unread ? 'Release notifications: new update' : 'Release notifications');
  ui.notificationsBtn.title = unread ? 'A new Windows desktop release is available' : 'Release notifications';
}

function acknowledgeDesktopRelease(tag) {
  if (!tag || !state.releaseStateLoaded || tag === state.lastSeenDesktopReleaseTag) return;
  state.lastSeenDesktopReleaseTag = tag;
  updateReleaseBadge();
  send({ c: 'release_seen', tag });
}

function renderDesktopReleases(releases) {
  const cards = releases.map((release) => {
    const card = document.createElement('article');
    card.className = 'release-card';

    const heading = document.createElement('div');
    heading.className = 'release-card-heading';
    const title = document.createElement('h3');
    const releaseUrl = safeHttpsUrl(release.html_url);
    if (releaseUrl) {
      const link = document.createElement('a');
      link.href = releaseUrl;
      link.target = '_blank';
      link.rel = 'noopener noreferrer';
      link.textContent = release.name || release.tag_name;
      title.appendChild(link);
    } else {
      title.textContent = release.name || release.tag_name;
    }
    const tag = document.createElement('span');
    tag.className = 'release-tag';
    tag.textContent = release.tag_name;
    heading.append(title, tag);
    card.appendChild(heading);

    const published = release.published_at || release.created_at;
    const date = document.createElement('p');
    date.className = 'release-date';
    date.textContent = `${release.prerelease ? 'Pre-release · ' : ''}${published ? new Date(published).toLocaleDateString() : 'Publication date unavailable'}`;
    card.appendChild(date);

    if (release.body) {
      const notes = document.createElement('p');
      notes.className = 'release-notes';
      notes.textContent = release.body.trim();
      card.appendChild(notes);
    }

    const links = document.createElement('div');
    links.className = 'release-links';
    (release.assets || []).forEach((asset) => {
      const assetUrl = safeHttpsUrl(asset.browser_download_url);
      if (!assetUrl) return;
      const assetLink = document.createElement('a');
      assetLink.href = assetUrl;
      assetLink.target = '_blank';
      assetLink.rel = 'noopener noreferrer';
      assetLink.textContent = `Download ${asset.name}`;
      // links.appendChild(assetLink);
    });
    if (releaseUrl) {
      const notesLink = document.createElement('a');
      notesLink.href = releaseUrl;
      notesLink.target = '_blank';
      notesLink.rel = 'noopener noreferrer';
      notesLink.textContent = 'View release on GitHub';
      links.appendChild(notesLink);
    }
    if (links.childElementCount) card.appendChild(links);
    return card;
  });
  ui.releaseList.replaceChildren(...cards);
}

async function fetchDesktopReleaseData() {
  const releases = [];
  let pageNumber = 1;
  while (true) {
    const url = new URL(DESKTOP_RELEASES_API_URL);
    url.searchParams.set('per_page', '100');
    url.searchParams.set('page', String(pageNumber));
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 15000);
    let response;
    try {
      response = await fetch(url.href, { signal: controller.signal });
    } finally {
      clearTimeout(timeout);
    }
    if (!response.ok) throw new Error(`GitHub returned HTTP ${response.status}`);
    const page = await response.json();
    if (!Array.isArray(page)) throw new Error('GitHub returned an unexpected release response');
    releases.push(...page);
    if (page.length < 100) break;
    pageNumber += 1;
  }
  return releases
    .filter((release) => !release.draft && typeof release.tag_name === 'string' && release.tag_name.startsWith(DESKTOP_RELEASE_TAG_PREFIX))
    .sort((a, b) => new Date(b.published_at || b.created_at || 0) - new Date(a.published_at || a.created_at || 0));
}

async function checkDesktopReleases({ manual = true } = {}) {
  if (state.releaseCheckPromise) return state.releaseCheckPromise;
  if (manual) state.releaseAutoCheckStarted = true;
  ui.checkForUpdatesBtn.disabled = true;
  ui.checkForUpdatesBtn.innerHTML = '<i class="bi bi-arrow-repeat" aria-hidden="true"></i> Checking…';
  ui.releaseStatus.textContent = 'Checking GitHub for Windows desktop releases…';

  state.releaseCheckPromise = (async () => {
    try {
      state.desktopReleases = await fetchDesktopReleaseData();
      state.latestDesktopReleaseTag = state.desktopReleases[0]?.tag_name || '';
      renderDesktopReleases(state.desktopReleases);
      updateReleaseBadge();
      if (!state.desktopReleases.length) {
        ui.releaseStatus.textContent = `No releases tagged “${DESKTOP_RELEASE_TAG_PREFIX}…” were found in the public test repository.`;
      } else if (state.latestDesktopReleaseTag !== state.lastSeenDesktopReleaseTag) {
        ui.releaseStatus.textContent = `New Windows desktop release: ${state.latestDesktopReleaseTag}`;
      } else {
        ui.releaseStatus.textContent = `You’re up to date. Found ${state.desktopReleases.length} matching release${state.desktopReleases.length === 1 ? '' : 's'}.`;
      }
      if (ui.releaseDialog.open && state.latestDesktopReleaseTag) {
        acknowledgeDesktopRelease(state.latestDesktopReleaseTag);
      }
    } catch (error) {
      const detail = error.name === 'AbortError' ? 'The request timed out.' : error.message;
      ui.releaseStatus.textContent = `Couldn’t check GitHub releases. ${detail} You can try again.`;
    } finally {
      ui.checkForUpdatesBtn.disabled = false;
      ui.checkForUpdatesBtn.innerHTML = '<i class="bi bi-arrow-clockwise" aria-hidden="true"></i> Check for updates';
      state.releaseCheckCompleted = true;
      state.releaseCheckPromise = null;
    }
  })();
  return state.releaseCheckPromise;
}

/* --------------------------------------------------------------- media --- */

async function ensureMedia() {
  if (state.localStream) return state.localStream;
  try {
    state.localStream = await navigator.mediaDevices.getUserMedia({
      audio: true,
      video: { width: { ideal: 1280 }, height: { ideal: 720 } },
    });
  } catch (err) {
    systemMessage(`Camera/microphone unavailable (${err.name}). Continuing in text-only mode.`);
    state.localStream = null;
    return null;
  }
  ui.localVideo.srcObject = state.localStream;
  applyTrackToggles();
  return state.localStream;
}

// function applyTrackToggles() {
//   if (!state.localStream) return;
//   state.localStream.getAudioTracks().forEach((t) => (t.enabled = state.micOn));
//   state.localStream.getVideoTracks().forEach((t) => (t.enabled = state.camOn));
//   ui.micBtn.innerHTML = state.micOn ? '<i class="bi bi-mic"></i>' : '<i class="bi bi-mic-mute"></i>';
//   ui.camBtn.innerHTML = state.camOn ? '<i class="bi bi-camera-video"></i>' : '<i class="bi bi-camera-video-off"></i>';
//   ui.micBtn.setAttribute('aria-pressed', String(state.micOn));
//   ui.camBtn.setAttribute('aria-pressed', String(state.camOn));
// }


function applyTrackToggles() {
    if (state.localStream) {
        state.localStream.getAudioTracks().forEach((t) => (t.enabled = state.micOn));
        state.localStream.getVideoTracks().forEach((t) => (t.enabled = state.camOn));
    }

    // Toggle local camera preview / placeholder
    const showPlaceholder = !state.camOn || !state.localStream;

    ui.localVideo.hidden = showPlaceholder;
    ui.localPlaceholder.hidden = !showPlaceholder;

    ui.micBtn.innerHTML = state.micOn
        ? '<i class="bi bi-mic"></i>'
        : '<i class="bi bi-mic-mute"></i>';

    ui.camBtn.innerHTML = state.camOn
        ? '<i class="bi bi-camera-video"></i>'
        : '<i class="bi bi-camera-video-off"></i>';

    ui.micBtn.setAttribute('aria-pressed', String(state.micOn));
    ui.camBtn.setAttribute('aria-pressed', String(state.camOn));
}

/*  webrtc --- */

function createPeerConnection() {
  const pc = new RTCPeerConnection({ iceServers: state.iceServers, bundlePolicy: 'max-bundle' });
  state.pc = pc;
  state.pendingIce = [];
  state.haveRemoteDescription = false;

  pc.onicecandidate = (event) => {
    if (event.candidate) {
      send({ c: 'signal', data: { kind: 'ice', candidate: event.candidate.toJSON() } });
    }
  };

  pc.ontrack = (event) => {
    if (ui.remoteVideo.srcObject !== event.streams[0]) {
      ui.remoteVideo.srcObject = event.streams[0];
    }
    hideOverlay();
  };

  pc.onconnectionstatechange = () => {
    setBadge(pc.connectionState);
    if (pc.connectionState === 'connected') {
      hideOverlay();
    } else if (pc.connectionState === 'failed') {
      systemMessage('Media connection failed - text chat still runs over iroh.');
    }
  };

  pc.ondatachannel = (event) => attachDataChannel(event.channel);

  pc.onnegotiationneeded = async () => {
    if (!state.initiator) return;
    try {
      state.makingOffer = true;
      await pc.setLocalDescription(await pc.createOffer());
      send({ c: 'signal', data: { kind: 'sdp', sdp: pc.localDescription.toJSON() } });
    } catch (err) {
      systemMessage(`Could not create an offer: ${err.message}`);
    } finally {
      state.makingOffer = false;
    }
  };

  return pc;
}

function addLocalTracks(pc) {
  if (state.localStream) {
    state.localStream.getTracks().forEach((track) => pc.addTrack(track, state.localStream));
  } else if (state.initiator) {
    // No camera here, but we still want to receive the stranger's media.
    pc.addTransceiver('video', { direction: 'recvonly' });
    pc.addTransceiver('audio', { direction: 'recvonly' });
  }
}

function attachDataChannel(channel) {
  state.dc = channel;
  channel.onopen = () => setBadge('connected');
  channel.onclose = () => {
    if (state.dc === channel) state.dc = null;
  };
  channel.onmessage = (event) => {
    let msg;
    try {
      msg = JSON.parse(event.data);
    } catch (err) {
      return;
    }
    if (msg.t === 'chat' && typeof msg.text === 'string') {
      addMessage(msg.text.slice(0, 4000), 'them');
    } else if (msg.t === 'typing') {
      ui.typing.hidden = !msg.on;
    }
  };
}

async function onMatched(msg) {
  state.peer = msg.peer_id;
  state.initiator = !!msg.initiator;
  state.status = 'matched';
  clearChat();
  ui.peerName.textContent = msg.peer_nick || 'stranger';
  ui.peerId.textContent = (msg.peer_id || '').slice(0, 8);
  systemMessage(`You are now chatting with a stranger (${(msg.peer_id || '').slice(0, 8)}).`);
  showOverlay('Connecting...', 'Exchanging WebRTC details over iroh.', true);
  refreshControls();

  await ensureMedia();
  const pc = createPeerConnection();
  if (state.initiator) {
    attachDataChannel(pc.createDataChannel('chat', { ordered: true }));
  }
  addLocalTracks(pc);
}

async function onSignal(data) {
  const pc = state.pc;
  if (!pc || !data) return;
  try {
    if (data.kind === 'sdp') {
      const description = new RTCSessionDescription(data.sdp);
      if (description.type === 'offer') {
        await pc.setRemoteDescription(description);
        state.haveRemoteDescription = true;
        await flushIce();
        await pc.setLocalDescription(await pc.createAnswer());
        send({ c: 'signal', data: { kind: 'sdp', sdp: pc.localDescription.toJSON() } });
      } else if (description.type === 'answer') {
        await pc.setRemoteDescription(description);
        state.haveRemoteDescription = true;
        await flushIce();
      }
    } else if (data.kind === 'ice') {
      const candidate = new RTCIceCandidate(data.candidate);
      if (state.haveRemoteDescription) {
        await pc.addIceCandidate(candidate);
      } else {
        state.pendingIce.push(candidate);
      }
    }
  } catch (err) {
    systemMessage(`Signalling error: ${err.message}`);
  }
}

async function flushIce() {
  const queued = state.pendingIce.splice(0);
  for (const candidate of queued) {
    try {
      await state.pc.addIceCandidate(candidate);
    } catch (err) {
      /* a stale candidate is not fatal */
    }
  }
}

function teardownPeer() {
  if (state.dc) {
    try { state.dc.close(); } catch (err) { /* ignore */ }
    state.dc = null;
  }
  if (state.pc) {
    state.pc.onicecandidate = null;
    state.pc.ontrack = null;
    state.pc.ondatachannel = null;
    state.pc.onnegotiationneeded = null;
    try { state.pc.close(); } catch (err) { /* ignore */ }
    state.pc = null;
  }
  state.pendingIce = [];
  state.haveRemoteDescription = false;
  state.peer = null;
  ui.remoteVideo.srcObject = null;
  ui.typing.hidden = true;
  setBadge('');
}

function onEnded(reason) {
  teardownPeer();
  // The node sends a fresh `state` right behind this event; it is the
  // authority on whether we go back to searching or to idle.
  if (state.status === 'matched') state.status = 'searching';
  ui.peerName.textContent = 'No stranger yet';
  ui.peerId.textContent = '';
  systemMessage(`Stranger disconnected (${reason}).`);
  refreshControls();
}

/* --- ui --- */

function setDot(kind) {
  ui.dot.className = `dot ${kind}`.trim();
}

function setBadge(text) {
  ui.connBadge.textContent = text || '';
  ui.connBadge.hidden = !text;
}

function showOverlay(title, sub, spinning) {
  ui.overlayTitle.textContent = title;
  ui.overlaySub.textContent = sub;
  ui.spinner.hidden = !spinning;
  ui.overlay.hidden = false;
}

function hideOverlay() {
  ui.overlay.hidden = true;
}

function refreshControls() {
  const matched = state.status === 'matched';
  const searching = state.status === 'searching';
  ui.startBtn.disabled = matched || searching;
  ui.nextBtn.disabled = !matched;
  ui.stopBtn.disabled = !(matched || searching);
  ui.input.disabled = !matched;
  ui.emojiToggle.disabled = !matched;
  ui.sendBtn.disabled = !matched;
  if (!matched) closeEmojiPicker();
  if (searching && !matched) {
    showOverlay('Looking for someone...', 'Scanning the swarm for a stranger.', true);
  } else if (!matched && !searching) {
    showOverlay('Not connected', 'Press Start to meet a stranger.', false);
  }
}

function addMessage(text, who, via) {
  const node = document.createElement('div');
  node.className = `msg ${who}`;
  node.textContent = text;
  if (via) {
    const tag = document.createElement('span');
    tag.className = 'via';
    tag.textContent = `via ${via}`;
    node.appendChild(tag);
  }
  ui.messages.appendChild(node);
  ui.messages.scrollTop = ui.messages.scrollHeight;
}

function systemMessage(text) {
  addMessage(text, 'sys');
}

function clearChat() {
  ui.messages.replaceChildren();
}

function appendLog(text, level) {
  const line = document.createElement('div');
  if (level && level !== 'info') line.className = level;
  line.textContent = text;
  ui.log.appendChild(line);
  while (ui.log.childElementCount > 200) ui.log.removeChild(ui.log.firstChild);
  ui.log.scrollTop = ui.log.scrollHeight;
}

/* ------------------------------------------------------------- actions --- */

async function start() {
  await ensureMedia();
  state.status = 'searching';
  send({ c: 'start' });
  refreshControls();
}

function next() {
  if (state.status !== 'matched') return;
  teardownPeer();
  state.status = 'searching';
  clearChat();
  send({ c: 'next' });
  refreshControls();
}

function stop() {
  teardownPeer();
  state.status = 'idle';
  send({ c: 'stop' });
  refreshControls();
}

function sendChat(text) {
  const payload = text.trim().slice(0, 2000);
  if (!payload || state.status !== 'matched') return;
  if (state.dc && state.dc.readyState === 'open') {
    state.dc.send(JSON.stringify({ t: 'chat', text: payload }));
    addMessage(payload, 'me');
  } else {
    send({ c: 'chat', text: payload });
    addMessage(payload, 'me', 'iroh');
  }
}

function sendTyping(on) {
  if (state.status !== 'matched') return;
  if (state.dc && state.dc.readyState === 'open') {
    state.dc.send(JSON.stringify({ t: 'typing', on }));
  } else {
    send({ c: 'typing', on });
  }
}

function closeEmojiPicker() {
  ui.emojiPicker.classList.remove('active');
  ui.emojiToggle.setAttribute('aria-expanded', 'false');
}


function openEmojiPicker() {
  if (ui.emojiToggle.disabled) return;
  ui.emojiPicker.classList.add('active');
  ui.emojiToggle.setAttribute('aria-expanded', 'true');
}

function insertEmoji(emoji) {
  const start = ui.input.selectionStart ?? ui.input.value.length;
  const end = ui.input.selectionEnd ?? start;
  const value = ui.input.value;
  const next = `${value.slice(0, start)}${emoji}${value.slice(end)}`;
  if (next.length > ui.input.maxLength) return;
  ui.input.value = next;
  const cursor = start + emoji.length;
  ui.input.focus();
  ui.input.setSelectionRange(cursor, cursor);
  closeEmojiPicker();
  sendTyping(true);
}


/*  wiring -- */

ui.startBtn.addEventListener('click', start);
ui.nextBtn.addEventListener('click', next);
ui.stopBtn.addEventListener('click', stop);

ui.micBtn.addEventListener('click', () => {
  state.micOn = !state.micOn;
  applyTrackToggles();
});
ui.camBtn.addEventListener('click', () => {
  state.camOn = !state.camOn;
  applyTrackToggles();
});

ui.composer.addEventListener('submit', (event) => {
  event.preventDefault();
  sendChat(ui.input.value);
  ui.input.value = '';
  sendTyping(false);
});

ui.emojiToggle.addEventListener('click', () => {
  if (!ui.emojiPicker.classList.contains('active')) openEmojiPicker();
  else closeEmojiPicker();
});

ui.emojiPicker.addEventListener('click', (event) => {
  const button = event.target.closest('button');
  if (button) insertEmoji(button.textContent);
});

document.addEventListener('click', (event) => {
  if (ui.emojiPicker.classList.contains('active') && !event.target.closest('.emoji-picker-wrap')) {
    closeEmojiPicker();
  }
});


ui.input.addEventListener('input', () => {
  const now = Date.now();
  if (now - state.typingSentAt > 1500) {
    state.typingSentAt = now;
    sendTyping(true);
  }
  clearTimeout(state.typingTimer);
  state.typingTimer = setTimeout(() => {
    state.typingSentAt = 0;
    sendTyping(false);
  }, 2500);
});

document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape') {
    event.preventDefault();
    if (ui.emojiPicker.classList.contains('active')) closeEmojiPicker();
    if (ui.settings.open) ui.settings.close();
    else if (ui.donate.open) ui.donate.close();
    else if (ui.releaseDialog.open) ui.releaseDialog.close();
    else if (state.status === 'matched') next();
  }
});

ui.settingsBtn.addEventListener('click', () => ui.settings.showModal());
ui.donateBtn.addEventListener('click', () => ui.donate.showModal());
ui.notificationsBtn.addEventListener('click', () => {
  ui.releaseDialog.showModal();
  if (state.desktopReleases.length) {
    renderDesktopReleases(state.desktopReleases);
    acknowledgeDesktopRelease(state.latestDesktopReleaseTag);
  } else if (!state.releaseCheckCompleted && !state.releaseCheckPromise) {
    state.releaseAutoCheckStarted = true;
    checkDesktopReleases({ manual: false });
  }
});
ui.checkForUpdatesBtn.addEventListener('click', () => checkDesktopReleases({ manual: true }));

ui.copyTicket.addEventListener('click', async () => {
  ui.ticketOut.select();
  try {
    await navigator.clipboard.writeText(ui.ticketOut.value);
    appendLog('ticket copied to clipboard');
  } catch (err) {
    document.execCommand('copy');
  }
});
ui.addSeed.addEventListener('click', () => {
  const ticket = ui.seedInput.value.trim();
  if (!ticket) return;
  send({ c: 'add_bootstrap', ticket });
  ui.seedInput.value = '';
});
ui.nickInput.addEventListener('change', () => {
  send({ c: 'set_nick', nick: ui.nickInput.value.trim() });
});

window.addEventListener('beforeunload', () => stop());

connectIpc();
refreshControls();
