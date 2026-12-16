


# Working

1. **Discovery.** Every node answers the `/domegle/lobby/1` ALPN and, every few
   seconds, dials a handful of peers it already knows (plus one seed) to swap
   rosters. One live seed ticket is enough to join; after that the roster spreads
   epidemically and the swarm survives the seed going offline. If the installed
   iroh build has gossip, presence is *also* broadcast on the global topic and
   both sources feed the same directory.
2. **Pairing.** While you are searching, the node picks a random peer from the
   directory and dials `/domegle/signal/1` with a `match_req`. The other side
   answers `match_ok` only if it is also searching, not already in a chat, and
   has not just chatted with you. Simultaneous dials are broken by node id, so
   exactly one of the two attempts survives.
3. **Signalling.** The paired iroh bi-stream carries newline-delimited JSON: the
   WebRTC offer/answer (`sdp`), trickled ICE candidates (`ice`), typing state,
   and `bye`.
4. **Media.** The page runs a normal `RTCPeerConnection`. Text prefers the
   WebRTC data channel; if that never opens, chat falls back to the iroh stream,
   which is already NAT-traversed — so text always works even when WebRTC
   cannot connect.

`Next` closes the session, tells the stranger, and drops straight back into the
search loop. You will not be paired with the same person again for
`rematch_cooldown` seconds.

<p align="center">
<img src="assets/desktop-working.png" width="50%">
</p>

