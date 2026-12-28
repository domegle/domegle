<div align="center">

<p>


<img src="assets/banner/hero.png" alt="domegle" width="700" style="
border-radius:5px">


</p>


<p align="center">
  <strong><a href="https://github.com/domegle/domegle/releases/tag/domegle-desktop-windows-v1.0.0">Get Domegle for Windows</a></strong>
  &nbsp; · &nbsp;
  <strong><a href="https://github.com/domegle/domegle/releases/tag/android-v1.0.0">Get the Android APK</a></strong><br>
  <a href="#run-on-desktop">Linux &amp; macOS</a> &nbsp; · &nbsp;
  <a href="webchat/">Web client</a> &nbsp; · &nbsp;
  <a href="#self-hosting">Self-hosting</a>
</p>


<a href="LICENSE">
<img src="https://img.shields.io/badge/license-AGPL--3.0-a3e635?style=flat-square&labelColor=0c0e12&color=a3e635" alt="AGPL-3.0">
</a>

<br>
<a href="#self-hosting"> <img src="assets/badges/badge-selfhost.svg" alt="Self host Domegle" height="40"></a>


<br>


<a href="https://buymeacoffee.com/domegle"><img src="assets/badges/badge-coffee.svg" alt="Support Domegleon Buy me a coffee" height="40"></a>
<a href="https://ko-fi.com/johnpinto"><img src="assets/badges/badge-kofi.svg" alt="Support Domegle on Ko-fi" height="40"></a>
</div>

<br>

> [!IMPORTANT]
> **18+ only.** Chats are unmoderated. Keep personal details private and use **Stop** to leave at any time.

## Try Domegle
| Platform | Apps |
|----------|--------|
| Windows 11 · x64 | Download [`Domegle.exe`][windows] or extract [`📂 Domegle-Windows-Desktop.7z`][windows] and run the app inside. |
| Android (8+)| `Domegle.apk` from [releases](https://github.com/domegle/domegle/releases) |
| Linux & macOS | [Run the desktop app from source](#run-on-desktop). |
| Browser | [Build the web client](webchat/#build) and open it locally, or [deploy it over HTTPS](webchat/#deploy). |





## Quick Start

### Desktop

```shell
cd desktop
```

Install requirements
```
pip install -r requirements.txt
```
Run 
```shell
python -m domegle
```
### Domegle Website (wasm)
Go to [webchat/](webchat/)

### Android
Go to [android/](android/)




## Why Domegle

Random chat systems normally concentrate discovery, matching, signalling, media relaying, and moderation in a central service. That approach is operationally straightforward, but creates a platform dependency and a central point at which availability, user metadata, and policy decisions are concentrated.

Domegle explores a different division of responsibilities:
- nodes discover other nodes through a distributed peer directory (seeded by configurable bootstrap nodes);
- a node independently selects and requests a random match;
- iroh transports discovery, matching, WebRTC signalling, and resilient fallback text chat;
- WebRTC carries live camera, microphone, and preferred low-latency text traffic directly between paired browsers;
- the desktop interface is implemented as a local web page embedded in Qt WebEngine.


<div align="center">
<img src="assets/domegle-p2p-sketch.png" width="700">
</div>

Together, these choices mean there is no central point of failure. The principal design goals are decentralised discovery, direct peer-to-peer media where possible, a standard browser WebRTC implementation, and a user interface that can be developed and tested as ordinary HTML, CSS, and JavaScript. Because every supporting service is replaceable, running any part of the network is optional, see [Self-Hosting](#self-hosting)
if you want to operate one.


## Self-Hosting
Run your own piece of the network instead of depending on someone else's. The web app is for using it; the infrastructure below is for supporting it. Nothing is required to be run by any single person.

### Client
####  Domegle Website (wasm)

The whole node runs inside the tab. `iroh` is compiled to `wasm32-unknown-unknown`
with `wasm-bindgen`, so the page binds a real iroh endpoint, discovers strangers,
pairs with one, and relays the WebRTC handshake with no signalling server
anywhere in the path.

Go to [webchat](webchat/) and follow the instructions to host a web client.

### Infrastructure
Bootstrap nodes help peers find the network, relays carry streams and chat, and STUN/TURN servers help browsers connect through NAT. Run your own or use ones you trust — the client works as long as some set of them exists.



#### Bootstrap node
A lightweight rendezvous service. Clients announce themselves and get back a random sample of peers; the node federates with other bootstrap nodes. It is unlisted: it never matches anyone and never relays media. See [bootstrap/](/bootstrap/).




#### Iroh Relay and DNS
By default, all client applications (Linux, Windows, macOS, and WebAssembly/WASM) ship with a standard configuration that utilizes the public relay and DNS services hosted by n0-computer.
To maximize privacy, guarantee offline reliability, or optimize data routing paths, you can completely host and configure your own isolated network infrastructure.

##### Architecture Control
- Flexible Scaling: You can add, remove, or swap as many custom Iroh relay nodes and DNS servers as your architecture demands.
- 100% Open Source: The exact codebase powering the default network topology is open-source. Anyone can deploy private instances without vendor lock-in.


##### Official Hosting Resources
If you want to spin up your own instances, use the official, open-source repositories maintained by the core team:
- [n0-computer Iroh Repository](https://github.com/n0-computer/iroh) – The primary monorepo containing the foundational routing engines and network stack components.
- [Iroh Relay Service Component](https://github.com/n0-computer/iroh/tree/main/iroh-relay) – The official server implementation designed to manage peer traffic distribution when direct connections are unavailable.
- [Iroh DNS / Pkarr Documentation](https://iroh.computer/docs/layers/naming)  -  Iroh DNS

#### 🗄️ STUN and TURN servers

By default, this application relies on public STUN and TURN infrastructure to facilitate WebRTC peer-to-peer connections. However, for enhanced privacy, lower latency, or strict corporate environments, you can entirely decouple your deployment from our servers.

The application natively supports configuring one or multiple custom STUN and TURN servers.

##### How It Works

- STUN Servers: Used to discover your public IP address. Because they only fetch network metadata, they consume virtually no bandwidth. You can list multiple STUN servers for redundancy.

- TURN Servers: Used as a fallback relay when a direct peer-to-peer connection is blocked by strict firewalls or symmetric NATs. They stream the actual media/data payload and require significant bandwidth.

If you decide to spin up your own self-hosted cluster, we highly recommend using [Coturn](https://github.com/coturn/coturn). It is an open-source, battle-tested, high-performance implementation that combines both STUN and TURN functionalities into a single lightweight daemon.


## Support
Domegle is free and stays free: AGPL, no paid tier, nothing held back for sponsors. If it replaced a paid omegle clone for you and you'd like to chip in, there's Buy Me a Coffee, Ko-fi and Crypto. A star, a bug report or a pull request helps just as much.

<a href="https://buymeacoffee.com/domegle"><img src="assets/badges/badge-coffee.svg" alt="Support Domegle on Buy me a coffee" height="40"></a>
<a href="https://ko-fi.com/johnpinto"><img src="assets/badges/badge-kofi.svg" alt="Support Domegle on Ko-fi" height="40"></a>


**Crypto**
<table >
<tr>
<td>Bitcoin</td>
<td>bc1q0xlqypevphq5lcpqkcpw3pcj4jwv980f2fxtj0</td>
</tr>
<td>Ethereum</td>
<td>0xcA2A6D0491c083bc5979bA07E0C85DC58300481D</td>
</tr>
<td>Solana</td>
<td>6U4MhEnoNjixCSscVueXoUYSFHe4a9Sh5kbqjdrfoN12</td>
</tr>
</table>

## License

**Domegle's own code** is licensed under the [GNU AGPL v3.0](LICENSE). You can self-host, use,
modify and share it; if you run a modified version as a network service, you have to offer that
version's source under the same license.


[windows]: https://github.com/domegle/domegle/releases/tag/domegle-desktop-windows-v1.0.0
[android]: https://github.com/domegle/domegle/releases/tag/android-v1.0.0