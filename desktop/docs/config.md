# Configuration

`~/.domegle/config.json` is written on first run. Notable keys:

* `bootstrap` — seed tickets. Built-in seeds are always merged back in.
* `ice_servers` — passed straight to `RTCPeerConnection`. Defaults to public
  STUN. **Add a TURN server here if you need media to traverse symmetric NATs**;
  without one, some peer pairs will fall back to text-over-iroh.
* `rematch_cooldown`, `dial_retry_cooldown`, `announce_interval`, `peer_ttl`,
  `fanout` — matchmaking and discovery tuning.