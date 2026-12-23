### ResourcePackManager Data Policy and Compliance

**ResourcePackManager**, developed by MagmaGuy for the Nightbreak game studio, can use the server magmaguy.com to get
resource packs to your players. This page lists what the plugin sends there, why, how long it is kept, and the setting
that turns it off. It describes the version of the plugin it came with. The data is used only for the purposes named
here.

This system complies with:

- **Directive 2000/31/EC** of the European Parliament and of the Council of 8 June 2000
- **Regulation (EU) 2022/2065** of the European Parliament and of the Council of 19 October 2022

To see what is stored, run `/rspm data_compliance_request`. It saves the pack data of your server, and the list of
Bedrock files, ports and addresses stored for your network, in `plugins/ResourcePackManager/data_compliance`.

To have your server's data taken down, contact MagmaGuy at `magmaguy/at\nightbreak.io` (replace `/at\ ` with `@`).

### What is stored on magmaguy.com

1. **The Java resource pack**
    - What: the merged pack, its SHA-1, the time of the last contact and a random ID. The plugin keeps the ID in its
      `data.yml` and uses it again after a restart.
    - When and why: when your server has no address of its own that players can download the pack from, or when a
      player's download failed everywhere else. Players then download the pack from magmaguy.com.
    - How long: a running server reports every 6 hours. The pack is deleted 24 hours after the last report. An ID
      without a pack is deleted after one hour.
    - Turn it off: `remoteHosting: false` in the plugin's `config.yml`.

2. **The Bedrock resource pack and item mappings**, only from servers behind a proxy and from servers whose Geyser runs
   as a separate program
    - What: both files, their size and SHA-1, the time of the upload and a random ID of the server.
    - Why: a proxy that cannot reach the server directly downloads them from magmaguy.com.
    - How long: uploaded again every 25 minutes while the server runs. Deleted when the server stops, and at the latest
      about 30 minutes after the last upload.
    - Turn it off: `remoteHosting: false`.

3. **The port and address of a server behind a proxy**
    - What: the server's IP address, its Minecraft port, the port of its pack web server, `selfHostExternalHost` if you
      set it, a random ID of the server and the time.
    - When: only if the server makes a Bedrock pack or has its own `selfHostPort`.
    - Why: your proxy looks up the port here, so that it can copy the server's resource pack.
    - Who can read it: only someone who has the network key that your proxy and servers share.
    - How long: renewed every 25 minutes while the server runs. Deleted when the server stops, and at the latest about
      30 minutes after the last renewal.
    - Turn it off: `endpointRegistry: false` on that server. `remoteHosting: false` turns it off too. Then set
      `selfHostPort: -1` and give `networkHttpOffset-v2` on the server and `network-http-offset-v2` on the proxy the
      same value, so that the proxy still finds the port.

Requests for 2 and 3 contain the network key. The key itself is not stored. The data of one network is kept under the
first 32 characters of the key's SHA-256.

### What is sent but not stored with your data

- **Outside checks:** the plugin asks magmaguy.com to open the address of your pack, to see whether players can reach
  it. To find the server's public IP address it asks `api.ipify.org` or `checkip.amazonaws.com`. Turn both off with
  `outsideChecks: false` on servers and `outside-checks: false` on the proxy.
- **Looking up ports:** the proxy asks magmaguy.com for the ports of its servers. Turn it off with
  `endpoint-registry: false` on the proxy.

### Logs and backups

- Like most web servers, magmaguy.com keeps an access log for about two weeks. Each line has the IP address, the time,
  the requested address, the size of the answer and the name of the program that asked. This includes players who
  download a pack from magmaguy.com, and servers that send one of the requests above.
- Requests for 2 and 3 are also counted in a technical log for about two weeks. It replaces IP addresses and server IDs
  with codes.
- The number of pack downloads is counted in total, without noting who downloaded.
- The server is backed up once a week, encrypted. A backup can hold a copy of the data above as it was at that moment.
  Backups are kept for up to about six months.

### Data Policy

- **No Data Sales:** Data uploaded to Nightbreak is not, has never been, and will never be sold.
- **Compliance with Takedown Requests:** Nightbreak will comply with takedown requests from both server administrators
  and law enforcement agencies.
- **Your packs are not changed:** The files are stored and delivered exactly as your server sent them.

### Terms of service

As of writing this, the hosting service is provided for free for all users of ResourcePackManager.

It is the user's responsibility to ensure that the data uploaded to servers is not illegal and complies with any Mojang
TOS as defined in their EULA.

Abusing the service to host material other than resource packages may result in a permanent denial of service for the
offending IP.

The service may, at any time, cease or be modified in such a way that makes old versions unable to connect to it.

We reserve the right to unilaterally terminate this service at any time and for any reason.