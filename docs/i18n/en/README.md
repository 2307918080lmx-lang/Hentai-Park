[简体中文](../../../README.md) · [繁體中文](../zh-Hant/README.md) · [日本語](../ja/README.md) · [한국어](../ko/README.md) · [English](README.md) · [Español](../es/README.md) · [Русский](../ru/README.md) · [العربية](../ar/README.md)

<p align="center"><img src="../../images/banner.svg" alt="HentaiPark · 18+" width="100%"></p>

<p align="center"><strong>An adult content client. Discover, read, watch and collect in one place.</strong></p>

<p align="center">Browse doujinshi, hentai anime, JAV, photo galleries, videos, novels and games, then pick up where you left off.</p>

<p align="center">
  <a href="https://github.com/twobirdsfly/Hentai-Park/releases/latest"><img src="https://img.shields.io/github/v/release/twobirdsfly/Hentai-Park?label=Download&amp;color=C96442" alt="Download"></a>
  <img src="https://img.shields.io/badge/18%2B-Adult_content-C96442" alt="18+">
  <img src="https://img.shields.io/badge/Android_7.0%2B-333333" alt="Android 7.0+">
</p>

<p align="center"><a href="https://github.com/twobirdsfly/Hentai-Park/releases/latest">Download</a> · <a href="#screenshots">Product demo</a> · <a href="#features">Features</a> · <a href="#faq">FAQ</a> · <a href="https://github.com/twobirdsfly/Hentai-Park/issues">Feedback</a></p>

> **18+** Adults only, where permitted by local law. Content comes from third-party sites; HentaiPark does not host it.

## Download and platforms

- **Stable**: [v0.15.6](https://github.com/twobirdsfly/Hentai-Park/releases/tag/v0.15.6)
- **Preview**: [v0.17.2](https://github.com/twobirdsfly/Hentai-Park/releases/tag/v0.17.2)

HentaiPark started as an app just for Android phones. **The Android phone app is still the only version I recommend for everyday use.** It’s the only one whose layout and interactions I’ve tested and fine-tuned on real devices. The Android tablet experience and every other client are still prototypes.

- **Android phones and tablets** can both use the Android 7.0+ APK. Most devices take `arm64-v8a`. The tablet layout and controls are still being tried out.
- **iPhone and iPad** require iOS or iPadOS 15 or later. Sign the IPA before installing it.
- **Windows** has x64 and ARM64 installers and portable ZIPs.
- **macOS** has a native client in development. The current release has no macOS download.
- **Linux** [Build and install the native preview](../../linux/DEVELOPMENT.md) on Ubuntu 26.04 x86_64. There is no Linux release download yet.
- **Web** can be [self-hosted](../../../clients/web/DEPLOYMENT.md) for one user. Remote access requires an instance credential. Use HTTPS or connect over HTTP on a trusted private network. Data doesn’t sync automatically across clients.

[Platforms and installation](PLATFORMS.md)

<a id="screenshots"></a>

## Product demo

https://github.com/user-attachments/assets/d648927a-e4d6-48e8-b8c0-b77349ffd607

## Get started

1. In Discover, choose a category and browse sites, or search by work, tag, link or video code.
2. Open a work to read or watch. Add it to Favorites, or download it for offline use.
3. Resume from Home → Continue → All, and check new chapters in Favorites → Updates.

Configure sign-in under More → Sites and proxies under More → Network when needed.

<a id="features"></a>

## Features

| Feature | What you get |
| --- | --- |
| Discover and search | Filter by 2D, 3D and media type; search across sites, or jump to a work using a link or code. |
| Read and watch | Gossip articles and video; scrolling, paged and two-page comics; video episodes, speed and resume; novel bookmarks, notes and read-aloud. |
| Favorites and updates | Organize favorites, keep your progress, check new chapters and follow creators, channels or keywords. |
| Online games | Play browser games without installing packages, with fullscreen and optional virtual controls. |
| Offline and export | Download comics, videos, audio, novels, posts, article attachments and game resources; import and export CBZ, and export completed gallery chapters as PDF. |
| Rankings and image search | Browse doujinshi, anime and JAV rankings, or use an image to find candidate works. |
| Work information | Browse, search and filter work information, open original-site ranking details, and choose detail and search sites. |
| Site comments and live chat | Read comments, replies and images from supported sites, and show live chat in supported streams. |
| Translation and filters | Translate titles, chapter names, descriptions, tags, comments, text, text subtitles and live chat; current-language dictionaries take priority. Hide content by tag. |
| Privacy and backup | App lock, incognito browsing, blurred covers and screenshot blocking on supported platforms; back up favorites, progress, subscriptions and settings. |

## Supported sites and services

[View all sites, rankings and reverse image search services](SITES.md)

**Third-party plugins** are published and maintained independently by their authors. Repository recommendations in this README are for reference only. Before installing a plugin or an update, decide for yourself whether it is safe to use.

<a id="faq"></a>

## Limitations and FAQ

Tavern sends messages, chat history, character definitions, your persona and matching lorebook entries to your chosen AI service. Charges may apply. Incognito chats are not saved automatically, but generating a reply still sends this context. See [Tavern and lorebooks](SITES.md).

Online suggestions are off by default. Enabling them may send text to sites before you submit a search. Incognito mode disables online suggestions and pauses automatic checks for subscriptions, library changes and updates.

Reading, playback, comments, subscriptions and downloads vary by site. Check what the app offers for each site. Site updates may require an app upgrade.

Image search sends images to the selected service; local image search history is unencrypted. Passwords and cookies are visible during manual sign-in, so take care when sharing your screen.

**A site will not open or content is unavailable?**

Check your connection, then sign in, confirm your age or complete site verification as prompted. Some regions may require a VPN or proxy; content and access are controlled by the original site. For supported birthday checks, the app uses the fixed date 1999-12-31 only after local adult confirmation; it does not read your real birthday.

**Can I send comments or live chat?**

Comments, replies and live chat are read-only. When a game resource site requires a reply to unlock a link, the reply is shown first and sent only after you confirm.

**How do I keep favorites and progress?**

Export or restore .parkbak under More → Backup. Restore merges data and excludes downloaded files. Site sign-in and confirmation state, including cookies, can be included optionally for use on another device. Expired or device-bound sessions may require verification again. Backups containing site accounts or cookies require encryption.

Manual backups use password encryption by default. You can choose an unencrypted file only if it excludes credentials. It may still contain characters and chats. Automatic backups use the local encryption key. Upgrading leaves older plaintext files unchanged, so keep them private.

Web backups include model connection settings and parameters by default. Exporting model API keys requires explicit selection and encryption. Native library backups exclude model keys.

Online game saves are excluded from .parkbak. The separate in-game import/export covers only localStorage. It excludes IndexedDB and creates unencrypted files.

**How do I report an issue?**

Use Issues and include the app version, site and steps to reproduce. Redact accounts, cookies, tokens, backups and full signed URLs.

[Log guide](DIAGNOSTICS.md)

## Star History

<a href="https://www.star-history.com/#twobirdsfly/Hentai-Park&amp;Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=twobirdsfly/Hentai-Park&amp;type=Date&amp;theme=dark">
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=twobirdsfly/Hentai-Park&amp;type=Date">
    <img alt="Stars over time" src="https://api.star-history.com/svg?repos=twobirdsfly/Hentai-Park&amp;type=Date">
  </picture>
</a>

## How this got started

It started when a friend complained about how much trouble it was to find things. I thought I’d build them a little toy, and I didn’t expect so many people to take an interest.

The Android app was mostly done in about two weeks. I planned to bring it to other platforms next, but Claude banned my account, Gemini kept asking me to verify my identity, and GPT could get dumber at any moment. That slowed updates down quite a bit. For now, I recommend starting with the Android app.

If you run into a problem, please open an [issue](https://github.com/twobirdsfly/Hentai-Park/issues). [PRs](https://github.com/twobirdsfly/Hentai-Park/pulls) to improve the project are welcome too.

---

[AGPL-3.0 · License](../../../LICENSE) · [Third-party notices](../../licenses/README.md) · [Platforms](PLATFORMS.md)
