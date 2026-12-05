// Verifies the player page's direct-channel module (window.PupuP2P) as it actually ships:
// the script is extracted from PupuPlayerPage.kt and executed in a vm context per "device"
// with a fake WebRTC pair-up, so the §123 multi-peer rules are checked against the real JS:
//   - the owner answers EVERY viewer that offers on the same channel (map, not one peer);
//   - frame()/pageSend() fan out to every open peer;
//   - want/put stay point-to-point: the window answer reaches the viewer that asked;
//   - one peer's reconnect or close never touches the others;
//   - §124 dynamic `src:<sourceId>` channels: get-or-create, refused unknown names,
//     2 and 4 streams in parallel, leaving ONE leaves the rest (PAGE_DYNAMIC_CHANNELS_OK).
// Run: node scripts/page-p2p.test.mjs   (also part of scripts/verify-all-local.sh)
import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import vm from 'node:vm';

// --- the page under test ---------------------------------------------------------

const ktPath = new URL('../core/src/main/kotlin/app/pupu/watch/core/playback/PupuPlayerPage.kt', import.meta.url);
const kt = readFileSync(ktPath, 'utf8');
const openTag = kt.indexOf('<script>');
const closeTag = kt.indexOf('</script>', openTag);
assert(openTag >= 0 && closeTag > openTag, 'page script tags not found in PupuPlayerPage.kt');
const pageScript = kt.slice(kt.indexOf('\n', openTag) + 1, closeTag);
assert(pageScript.includes('window.PupuP2P'), 'extracted script must contain the P2P module');

// --- fake WebRTC -----------------------------------------------------------------
// SDPs carry the sender's pc id so the harness can wire the two ends without a network.
// Enough of the real dance: offer → answer → (then) ondatachannel → both opens, plus one
// ICE candidate after each local description.

let pcSeq = 0;
const pcRegistry = new Map();
// vm contexts each have their own ArrayBuffer constructor: bytes created by one device's
// page must be re-created in the receiving device's realm, exactly as a real network
// structured-clones them (otherwise `ev.data instanceof ArrayBuffer` drops them).
const realms = new Map();

function toReceiverRealm(data, realmId) {
    const AB = realmId !== undefined && realms.get(realmId);
    if (!AB || typeof data === 'string') return data;
    // instanceof is realm-local everywhere — the tag check is not.
    if (Object.prototype.toString.call(data) !== '[object ArrayBuffer]') return data;
    if (data instanceof AB) return data;
    const source = new Uint8Array(data);
    const copy = new AB(source.byteLength);
    new Uint8Array(copy).set(source);
    return copy;
}

class FakeDataChannel {
    constructor(label) {
        this.label = label;
        this.readyState = 'connecting';
        this.binaryType = 'blob';
        this.onopen = null;
        this.onclose = null;
        this.onmessage = null;
        this.other = null;
        this.realmId = undefined;
    }

    send(data) {
        if (this.readyState !== 'open') throw new Error('InvalidStateError: channel not open');
        // Ordered channel, synchronous delivery: the page's handlers are synchronous.
        if (this.other && this.other.onmessage) {
            this.other.onmessage({ data: toReceiverRealm(data, this.other.realmId) });
        }
    }

    close() {
        if (this.readyState === 'closed') return;
        this.readyState = 'closed';
        const other = this.other;
        if (other && other.readyState !== 'closed') other.readyState = 'closed';
        if (this.onclose) this.onclose();
        if (other && other.onclose) other.onclose();
    }
}

class FakeRTCPeerConnection {
    constructor() {
        this.id = 'pc' + ++pcSeq;
        this.onicecandidate = null;
        this.ondatachannel = null;
        this.localDesc = null;
        this.remoteDesc = null;
        this.localDcs = [];
        this.pairedDc = null;
        pcRegistry.set(this.id, this);
    }

    createDataChannel(label) {
        const dc = new FakeDataChannel(label);
        dc.realmId = this.realmId;
        this.localDcs.push(dc);
        return dc;
    }

    async createOffer() {
        return { type: 'offer', sdp: 'offer:' + this.id };
    }

    async createAnswer() {
        return { type: 'answer', sdp: 'answer:' + this.id };
    }

    async setLocalDescription(desc) {
        this.localDesc = desc;
        setTimeout(() => {
            if (this.onicecandidate) {
                this.onicecandidate({
                    candidate: { candidate: 'candidate:' + this.id, sdpMid: '0', sdpMLineIndex: 0 },
                });
            }
        }, 0);
    }

    async setRemoteDescription(desc) {
        this.remoteDesc = desc;
        if (desc.type !== 'answer') return;
        // The viewer applies the owner's answer: pair the two ends. The owner learns of
        // the channel first (ondatachannel), then both sides open — the real order.
        const ownerId = String(desc.sdp).slice('answer:'.length);
        const ownerPc = pcRegistry.get(ownerId);
        const viewerDc = this.localDcs[0];
        assert(viewerDc, 'the viewer must have created its DataChannel');
        const ownerDc = new FakeDataChannel(viewerDc.label);
        ownerDc.realmId = ownerPc && ownerPc.realmId;
        viewerDc.other = ownerDc;
        ownerDc.other = viewerDc;
        this.pairedDc = ownerDc;
        if (ownerPc && ownerPc.ondatachannel) ownerPc.ondatachannel({ channel: ownerDc });
        viewerDc.readyState = 'open';
        ownerDc.readyState = 'open';
        if (viewerDc.onopen) viewerDc.onopen();
        if (ownerDc.onopen) ownerDc.onopen();
    }

    async addIceCandidate() {
        // The harness wires connectivity itself; ICE payloads only need to be accepted.
    }

    close() {
        for (const dc of this.localDcs) dc.close();
        if (this.pairedDc) this.pairedDc.close();
        pcRegistry.delete(this.id);
    }
}

// --- devices ---------------------------------------------------------------------

const devices = Object.create(null);

function makeDevice(id) {
    const hostEvents = [];
    const failed = [];
    const sandbox = {
        console,
        setTimeout,
        clearTimeout,
        setInterval: () => 0, // the 300ms player tick is irrelevant to the P2P module
        clearInterval: () => {},
        btoa,
        atob,
        RTCPeerConnection: class extends FakeRTCPeerConnection {
            constructor() {
                super();
                this.realmId = id;
            }
        },
        requestAnimationFrame: () => 0,
        cancelAnimationFrame: () => {},
        performance: { now: () => Date.now() },
        location: { href: 'http://localhost/', search: '', hash: '' },
        navigator: { userAgent: 'pupu-page-test' },
        addEventListener: () => {},
        removeEventListener: () => {},
        document: makeDocument(),
    };
    sandbox.window = sandbox;
    sandbox.cefQuery = ({ request }) => {
        if (typeof request !== 'string' || !request.startsWith('P:')) return; // player state/events
        routeP(id, request.slice(2));
    };
    vm.createContext(sandbox);
    realms.set(id, vm.runInContext('ArrayBuffer', sandbox));
    vm.runInContext(pageScript, sandbox, { filename: 'pupu-player-page.js' });
    assert(sandbox.PupuP2P, 'the page must expose window.PupuP2P after load');
    const device = { id, PupuP2P: sandbox.PupuP2P, host: hostEvents, failed };
    devices[id] = device;
    return device;
}

function makeElement() {
    return {
        style: {},
        textContent: '',
        innerHTML: '',
        className: '',
        src: '',
        async: false,
        children: [],
        appendChild(child) { this.children.push(child); return child; },
        removeChild() {},
        addEventListener() {},
        removeEventListener() {},
        setAttribute() {},
        getAttribute() { return null; },
        canPlayType() { return ''; },
        play() { return Promise.resolve(); },
        pause() {},
    };
}

function makeDocument() {
    return {
        getElementById: () => makeElement(),
        createElement: () => makeElement(),
        head: makeElement(),
        body: makeElement(),
        addEventListener: () => {},
        visibilityState: 'visible',
    };
}

/** Page → host: signalling jumps between devices, everything else is a host event. */
function routeP(fromId, json) {
    const payload = JSON.parse(json);
    const from = devices[fromId];
    if (payload.t === 'offer' || payload.t === 'answer' || payload.t === 'candidate') {
        const target = devices[payload.toInstallationId];
        assert(target, 'signalling for an unknown device: ' + payload.toInstallationId);
        payload.fromInstallationId = fromId;
        target.PupuP2P.signal(payload.t, payload);
    } else if (payload.t === 'failed') {
        from.failed.push(payload);
    } else {
        from.host.push(payload);
    }
}

const settle = async () => {
    for (let i = 0; i < 5; i++) await new Promise((resolve) => setTimeout(resolve, 2));
};

const only = (device, type, ch) => device.host.filter((e) => e.t === type && (ch === undefined || e.ch === ch));

// --- scenarios -------------------------------------------------------------------

const owner = makeDevice('i_owner');
const v1 = makeDevice('i_v1');
const v2 = makeDevice('i_v2');

// 1. Two viewers attach on the SAME 'screen' channel: the owner answers both and sees
//    each page_on stamped with the sender's installationId. An announcement written
//    BEFORE anybody was attached must reach the first viewer (the old channel-level
//    outbox did that; per-peer queues alone would drop it).
owner.PupuP2P.pageSend('{"t":"page_state","url":"https://site.test/"}', 'screen');
for (const viewer of [v1, v2]) {
    viewer.PupuP2P.pageMode(true, 'screen');
    assert.equal(viewer.PupuP2P.connect('i_owner', 'ss_1', 'screen'), true);
    viewer.PupuP2P.pageSend('{"t":"page_on"}', 'screen'); // queued until its channel opens
}
await settle();
const opens = only(owner, 'open', 'screen');
assert.deepEqual(new Set(opens.map((e) => e.peer)), new Set(['i_v1', 'i_v2']),
    'the owner must see both viewers open, got ' + JSON.stringify(opens));
const pageOns = only(owner, 'page_on');
assert.equal(pageOns.length, 2, 'each viewer must be announced exactly once');
assert.deepEqual(new Set(pageOns.map((e) => e.peer)), new Set(['i_v1', 'i_v2']),
    'page_on must carry the sender as peer');
assert.equal(only(v1, 'page_state').length, 1,
    'the first viewer must receive what was announced before anyone attached');

// 2. A frame fans out to BOTH viewers byte-for-byte.
const frameA = Buffer.from('frame for everyone').toString('base64');
assert.equal(owner.PupuP2P.frame(frameA, 'screen'), true, 'an open channel must accept frames');
await settle();
for (const viewer of [v1, v2]) {
    const frames = only(viewer, 'page_frame');
    assert.equal(frames.length, 1, viewer.id + ' must receive the frame');
    assert.equal(frames[0].b64, frameA, viewer.id + ' must receive the exact bytes');
    assert.equal(frames[0].ch, 'screen');
}

// 3. Control strings fan out too (page_meta reaches every viewer once).
owner.PupuP2P.pageSend('{"t":"page_meta","w":1280,"h":720,"fps":5}', 'screen');
await settle();
assert.equal(only(v1, 'page_meta').length, 1, 'v1 must get page_meta');
assert.equal(only(v2, 'page_meta').length, 1, 'v2 must get page_meta');

// 4. want/put stay point-to-point: only v1 watches a file, the answer reaches v1 alone,
//    and with no peer id an unambiguous single peer still gets it (classic setup).
v1.PupuP2P.connect('i_owner', 'file-1', 'media');
await settle();
v1.PupuP2P.want(0, 4);
await settle();
const needs = only(owner, 'need');
assert.equal(needs.length, 1, 'the owner must be asked for a window');
assert.equal(needs[0].peer, 'i_v1', 'the request must name the viewer that asked');
const answer = Buffer.from('0123').toString('base64');
owner.PupuP2P.put(0, answer, 'i_v1');
await settle();
assert.equal(only(v1, 'deliver').length, 1, 'the asked viewer must get the window');
assert.equal(only(v2, 'deliver').length, 0, 'the other viewer must get nothing');
owner.PupuP2P.put(4, answer); // no id: exactly one open media peer — unambiguous
await settle();
assert.equal(only(v1, 'deliver').length, 2, 'a peer-less put must fall back to the sole peer');

// 5. v1 reconnects: only ITS connection is replaced — v2 keeps receiving throughout.
v1.PupuP2P.connect('i_owner', 'ss_1', 'screen');
v1.PupuP2P.pageSend('{"t":"page_on"}', 'screen');
await settle();
owner.host.length = 0;
v1.host.length = 0;
v2.host.length = 0;
const frameB = Buffer.from('after reconnect').toString('base64');
owner.PupuP2P.frame(frameB, 'screen');
await settle();
assert.equal(only(v2, 'page_frame').length, 1, 'v2 must survive v1\'s reconnect untouched');
assert.equal(only(v1, 'page_frame').length, 1, 'v1 must be back after its reconnect');

// 6. v1 leaves the channel: the owner learns WHICH peer closed, v2 keeps receiving.
v1.PupuP2P.close('screen');
await settle();
const closes = only(owner, 'closed', 'screen');
assert(closes.some((e) => e.peer === 'i_v1'), 'the owner must learn that v1 closed');
owner.host.length = 0;
v2.host.length = 0;
const frameC = Buffer.from('still shared').toString('base64');
owner.PupuP2P.frame(frameC, 'screen');
await settle();
assert.equal(only(v2, 'page_frame').length, 1, 'v2 must keep receiving after v1 left');

// 7. The owner's view of the world is the peer map, and nothing ever failed.
const state = JSON.parse(owner.PupuP2P.state());
assert(state.screen && state.screen.peers && state.screen.peers.i_v2,
    'owner state must list its screen peers, got ' + owner.PupuP2P.state());

// 8. The audio channel (§66) rides the same map: one viewer attaches on 'audio' and its
//    frames arrive there — and only there (v2 never attached to audio).
v1.PupuP2P.pageMode(true, 'audio');
assert.equal(v1.PupuP2P.connect('i_owner', 'as-1', 'audio'), true);
await settle();
owner.host.length = 0;
v1.host.length = 0;
v2.host.length = 0;
const audioPacket = Buffer.from('opus-packet-bytes').toString('base64');
assert.equal(owner.PupuP2P.frame(audioPacket, 'audio'), true, 'the audio channel must accept frames');
await settle();
const audioFrames = v1.host.filter((e) => e.t === 'page_frame' && e.ch === 'audio');
assert.equal(audioFrames.length, 1, 'the audio frame must reach the audio viewer');
assert.equal(audioFrames[0].b64, audioPacket, 'the audio bytes must arrive intact');
assert.equal(v2.host.filter((e) => e.t === 'page_frame' && e.ch === 'audio').length, 0,
    'audio must not leak to a viewer that never attached to it');
assert.equal(v2.host.filter((e) => e.t === 'page_frame').length, 0,
    'nor to any other channel of v2');

// 9. §124: an unknown channel name is REFUSED — never silently routed into 'media'
//    (the old chOf() fallback was a quiet data loss for dynamic channels).
owner.host.length = 0;
v1.host.length = 0;
v2.host.length = 0;
assert.equal(v1.PupuP2P.connect('i_owner', 'x', 'bogus-channel'), false,
    'an unknown channel must be refused, not opened as media');
assert(v1.failed.length > 0, 'the refusal must be reported to the host');
v1.failed.length = 0; // expected — keep the final all-clean check honest
v1.PupuP2P.pageSend('{"t":"page_on"}', 'bogus-channel'); // must not queue into media
v1.PupuP2P.close('bogus-channel');                       // must not take media down either
await settle();
assert.equal(only(owner, 'page_on').length, 0,
    'a pageSend on an unknown channel must not leak into media');
const mediaFrame = Buffer.from('media survives').toString('base64');
assert.equal(owner.PupuP2P.frame(mediaFrame, 'media'), true,
    'the media channel must stay open after a bogus close');
await settle();
// The media channel parses binaries as file windows (mode 'file'), so the bytes arrive
// as `deliver` — what matters is that they arrive at all.
assert.equal(only(v1, 'deliver').length, 1, 'media bytes must still flow to v1');
assert.equal(only(v1, 'page_frame').length, 0, 'and never as a page frame');

// 10. §124: two streams = two dynamic `src:<sourceId>` channels — created on demand, each
//     with its own page_on and its own frames; the fixed channels are untouched.
owner.host.length = 0;
v1.host.length = 0;
v2.host.length = 0;
v1.PupuP2P.pageMode(true, 'src:mv-a');
assert.equal(v1.PupuP2P.connect('i_owner', 'mv-a', 'src:mv-a'), true);
v1.PupuP2P.pageSend('{"t":"page_on"}', 'src:mv-a');
v1.PupuP2P.pageMode(true, 'src:mv-b');
assert.equal(v1.PupuP2P.connect('i_owner', 'mv-b', 'src:mv-b'), true);
v1.PupuP2P.pageSend('{"t":"page_on"}', 'src:mv-b');
await settle();
assert.deepEqual(new Set(only(owner, 'open').map((e) => e.ch)), new Set(['src:mv-a', 'src:mv-b']),
    'the owner must see one open per stream channel, got ' + JSON.stringify(only(owner, 'open')));
const streamPageOns = only(owner, 'page_on');
assert.deepEqual(new Set(streamPageOns.map((e) => e.ch)), new Set(['src:mv-a', 'src:mv-b']),
    'each stream must get its own page_on, got ' + JSON.stringify(streamPageOns));
assert(streamPageOns.every((e) => e.peer === 'i_v1'), 'each page_on must carry the viewer');
const streamFrameA = Buffer.from('stream a bytes').toString('base64');
assert.equal(owner.PupuP2P.frame(streamFrameA, 'src:mv-a'), true);
await settle();
assert.equal(only(v1, 'page_frame', 'src:mv-a').length, 1, 'the frame must land on its own channel');
assert.equal(only(v1, 'page_frame', 'src:mv-b').length, 0, 'and never on the other stream');
assert.equal(only(v1, 'page_frame', 'media').length, 0, 'nor on any fixed channel');

// 11. Four streams at once; leaving ONE leaves the rest — and the dynamic entry itself is
//     dropped (the fixed channels keep theirs). A second viewer on one stream proves the
//     multi-peer map works per stream channel too.
v1.PupuP2P.pageMode(true, 'src:mv-c');
assert.equal(v1.PupuP2P.connect('i_owner', 'mv-c', 'src:mv-c'), true);
v1.PupuP2P.pageSend('{"t":"page_on"}', 'src:mv-c');
v1.PupuP2P.pageMode(true, 'src:mv-d');
assert.equal(v1.PupuP2P.connect('i_owner', 'mv-d', 'src:mv-d'), true);
v1.PupuP2P.pageSend('{"t":"page_on"}', 'src:mv-d');
v2.PupuP2P.pageMode(true, 'src:mv-b');
assert.equal(v2.PupuP2P.connect('i_owner', 'mv-b', 'src:mv-b'), true);
v2.PupuP2P.pageSend('{"t":"page_on"}', 'src:mv-b');
await settle();
const ownerState4 = JSON.parse(owner.PupuP2P.state());
for (const key of ['src:mv-a', 'src:mv-b', 'src:mv-c', 'src:mv-d']) {
    assert(ownerState4[key] && Object.keys(ownerState4[key].peers).length >= 1,
        'the owner must hold ' + key + ', got ' + owner.PupuP2P.state());
}
assert.equal(Object.keys(ownerState4['src:mv-b'].peers).length, 2,
    'two viewers must share one stream channel, got ' + owner.PupuP2P.state());

owner.host.length = 0;
v1.PupuP2P.close('src:mv-a');
await settle();
assert(only(owner, 'closed', 'src:mv-a').some((e) => e.peer === 'i_v1'),
    'the owner must learn that v1 left stream a');
assert.equal(only(owner, 'closed').length, 1, 'only that channel may report a close');

owner.host.length = 0;
v1.host.length = 0;
v2.host.length = 0;
const restFrame = Buffer.from('the rest keep flowing').toString('base64');
const accepted = ['src:mv-b', 'src:mv-c', 'src:mv-d'].map((ch) => owner.PupuP2P.frame(restFrame, ch));
assert.deepEqual(accepted, [true, true, true], 'the other three channels must still accept frames');
assert.equal(owner.PupuP2P.frame(restFrame, 'src:mv-a'), false, 'a left channel must refuse frames');
await settle();
for (const ch of ['src:mv-b', 'src:mv-c', 'src:mv-d']) {
    assert.equal(only(v1, 'page_frame', ch).length, 1, 'v1 must keep receiving on ' + ch);
}
assert.equal(only(v1, 'page_frame', 'src:mv-a').length, 0, 'v1 must get nothing on the left channel');
assert.equal(only(v2, 'page_frame', 'src:mv-b').length, 1, "v2's own stream must be untouched");

const v1State = JSON.parse(v1.PupuP2P.state());
assert(!('src:mv-a' in v1State), 'close must drop the dynamic entry, got ' + v1.PupuP2P.state());
for (const key of ['src:mv-b', 'src:mv-c', 'src:mv-d', 'media', 'screen', 'audio']) {
    assert(key in v1State, 'everything else must stay, got ' + v1.PupuP2P.state());
}

// 12. §41 (разрез 7): `page_priority` rides the stream's own channel in BOTH directions —
//     the page never interprets control strings: it stamps `ch`/`peer` and forwards them
//     verbatim, so the feature needed no JS change at all.
owner.host.length = 0;
v1.PupuP2P.pageSend('{"t":"page_priority","p":1}', 'src:mv-b');
await settle();
const priorities = only(owner, 'page_priority');
assert.equal(priorities.length, 1, 'the owner must receive the class: ' + JSON.stringify(priorities));
assert.equal(priorities[0].ch, 'src:mv-b', 'the class must ride the stream channel');
assert.equal(priorities[0].peer, 'i_v1', 'the class must carry the viewer that sent it');
assert.equal(priorities[0].p, 1, 'the class must survive the wire verbatim');

v1.host.length = 0;
v2.host.length = 0;
owner.PupuP2P.pageSend('{"t":"page_priority","p":3}', 'src:mv-b');
await settle();
assert.equal(only(v1, 'page_priority', 'src:mv-b').length, 1,
    'the viewer must get it back on the same channel');
assert.equal(only(v2, 'page_priority', 'src:mv-b').length, 1,
    'and so must every other viewer of that stream');
assert.equal(only(v1, 'page_priority', 'src:mv-c').length, 0, 'never on a neighbouring stream');
assert.equal(only(v1, 'page_priority', 'media').length, 0, 'never on a fixed channel');

// 13. Shutdown: close() takes EVERY channel down — dynamic entries included; the fixed
//     ones stay as (now empty) parts of the page.
owner.PupuP2P.close();
const afterShutdown = JSON.parse(owner.PupuP2P.state());
assert(!Object.keys(afterShutdown).some((key) => key.indexOf('src:') === 0),
    'shutdown must drop every dynamic channel, got ' + owner.PupuP2P.state());
for (const key of ['media', 'screen', 'audio']) {
    assert.deepEqual(afterShutdown[key].peers, {}, 'shutdown must empty ' + key);
}

for (const device of [owner, v1, v2]) {
    assert.equal(device.failed.length, 0,
        device.id + ' must not report failures: ' + JSON.stringify(device.failed));
}

console.log('PAGE_P2P_MULTIPEER_OK');
console.log('PAGE_DYNAMIC_CHANNELS_OK');
console.log('PAGE_PRIORITY_WIRE_OK');
process.exit(0);
