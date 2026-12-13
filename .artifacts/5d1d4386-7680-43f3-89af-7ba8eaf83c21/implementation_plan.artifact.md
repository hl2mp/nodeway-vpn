# Plan: Fix Xray profile editor and native support

## Goal
Bring the Android profile editors (`index_ios17.html`, `m3.html`) in line with the Win64 reference (`code.html`) and with Xray config schema, and add missing native support (HTTP outbound, authority, encryption, udp relay, headerType, flow, reality for trojan/vmess, etc).

## Components
### Native (Kotlin)
- Add `HttpProfile` data class + parsing + builder support (currently only VLESS/VMess/Trojan/SS/Socks).
- Add `authority` and `encryption` fields to VlessProfile and TrojanProfile/VmessProfile where applicable.
- Add `headerType`, `flow`, `reality` support for trojan/vmess.
- Update `XrayConfigBuilder` for HTTP outbound and authority in grpcSettings.
- Update `XrayProfiles` and `ProfileStore`/`ServerProfile` to handle HTTP.
- Update `NodewayVpnService` ping to use HTTP (already uses buildSocks5Config).

### UI (HTML)
- `index_ios17.html` and `m3.html`: sync field visibility with Win64 `updateXrayProtocolFields`: protocol selector includes HTTP; UUID/password field shared; username/password for socks/http; method for ss; flow only for vless/trojan with tcp+tls/reality; headerType only tcp; mode only grpc/xhttp; authority for grpc; host/path only for ws/xhttp/httpupgrade; alpn only tls; fp/insecure only tls; reality only vless with raw/grpc/xhttp.
- Parse/build links for HTTP, authority, encryption, udp relay, plugin opts.
- Add httpTls checkbox.

## Verification
- Unit tests for profiles/config.
- Manual UI check.
