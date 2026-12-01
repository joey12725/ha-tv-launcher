# Security

Please report security problems privately through GitHub's "Report a vulnerability" button on this repository (Security → Advisories), not in a public issue.

Things to know when you deploy this:

- The launcher's config file on the TV (`/sdcard/Android/data/org.hatvlauncher/files/config.json`) contains every token you give it. Anything with ADB or root access to the TV can read it.
- The command receiver (`org.hatvlauncher.COMMAND`) is exported so that ADB and Home Assistant's `androidtv.adb_command` can use it. Other apps installed on the TV can send it commands too. Only install apps you trust on a TV that runs the launcher.
- The visualizer activity accepts a hub URL from an intent, but only `http://` URLs to loopback, private LAN or CGNAT (100.64.0.0/10) addresses with an explicit port.
- Network ADB (port 5555) gives full control of the TV. Keep it on your home network and turn it off on TVs you don't manage with these scripts.
- The companion service should only listen on your LAN. It never returns or logs message content.
