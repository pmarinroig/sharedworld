# SharedWorld

A Minecraft mod for playing with your friends without a dedicated server.
The worlds are saved on Google Drive or an S3 bucket, so anyone in the group
can join at any time without relying on the server owner.

[Modrinth](https://modrinth.com/mod/sharedworld) · [CurseForge](https://www.curseforge.com/projects/1504501) · [sharedworld.net](https://sharedworld.net)

## How it works

- Turn a singleplayer world (or a new one) into a shared world and invite
  your friends with a code.
- The first friend in hosts it from their own game. The others join through
  [e4mc](https://modrinth.com/mod/e4mc), through [Safra](https://modrinth.com/mod/safra)
  when everyone has it installed (a direct P2P path, relayed only when the
  punch fails), or through an address you set yourself (Tailscale, Radmin VPN,
  port forwarding).
- The world is saved to the owner's Google Drive or S3 bucket while you play
  and when the host leaves, so anyone in the group can host it next.

## Install

Get it from Modrinth or CurseForge, which install the dependencies for you.

| Loader | Minecraft |
| --- | --- |
| Fabric | 1.20-1.20.1, 1.21-1.21.1, 1.21.6-1.21.11, 26.1-26.3 |
| NeoForge | 1.21-1.21.1, 1.21.6-1.21.11 |
| Forge | 1.20.1 |

Fabric needs Fabric API. e4mc is how friends connect without any setup; if
you'd rather use your own address, set it under Settings → Advanced in
SharedWorld and e4mc isn't needed.

If Safra is installed, the host publishes through its P2P tunnel instead of
e4mc (every player needs Safra too, and e4mc can be removed). To keep using
e4mc anyway, set `"transport": "e4mc"` under `hosting` in
`config/sharedworld-client.json`.

## Storage

Each world lives in its owner's storage:

- **Google Drive**: SharedWorld only sees its own app folder, not the rest
  of your Drive.
- **An S3-compatible bucket** (Cloudflare R2, Backblaze B2, ...): no Google
  account needed.

How data is handled: [privacy policy](https://sharedworld.net/privacy) ·
[terms of service](https://sharedworld.net/terms)

## Contributing

Contributions are welcome.

## GitHub issues

This is a free-time project, so a bit of effort on your end helps a lot:
- First try updating the mod to see if the issue is resolved.
- Include relevant information, like MC version, mod version and logs.
- If my answer solved your problem, please say so. It lets me close the issue and helps others too.

## License

[MIT](./LICENSE)
