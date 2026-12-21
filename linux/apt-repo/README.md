# BTyPort APT Repository

> **Status:** Not yet live. For `v1.0.0`, install the `.deb` packages directly from GitHub Releases. The scripts and instructions below are kept for setting up a hosted APT repository later.

Signed APT repository hosted on GitHub Pages for `ibus-btyport` and `btyport-fcitx`. Part of [BTyPort](../../README.md).

## Architecture

A dedicated public repository (`DaoHeYan/btyport-apt`) hosts the static `gh-pages` APT tree while signing and indexing run in GitHub Actions of the source repository.

```text
Source repo: DaoHeYan/BTyPort                 Public Pages repo: DaoHeYan/btyport-apt
  .github/workflows/apt-repo.yml                gh-pages branch (static)
   |- download release .deb assets                |- pool/main/*.deb
   |- build-repo.sh generates APT index --push--> |- dists/stable/{InRelease,Release,Release.gpg}
   `- sign with GPG secret                        `- key.gpg
                                                  `- served at https://daoheyan.github.io/btyport-apt/
```

- The GPG private key exists only as a GitHub Actions secret in the source repository; the Pages repository contains only signed `.deb` packages, APT metadata, and the public key (no source code or private key).
- CI does not rebuild `.deb` files; it reuses uploaded GitHub Release assets and force-pushes a statelessly rebuilt tree.
- Public base URL: **`https://daoheyan.github.io/btyport-apt/`**

## User Installation (Ubuntu/Debian amd64)

```bash
curl -fsSL https://daoheyan.github.io/btyport-apt/key.gpg \
  | sudo gpg --dearmor -o /usr/share/keyrings/btyport-archive-keyring.gpg

echo "deb [signed-by=/usr/share/keyrings/btyport-archive-keyring.gpg] https://daoheyan.github.io/btyport-apt/ stable main" \
  | sudo tee /etc/apt/sources.list.d/btyport.list

sudo apt update
sudo apt install ibus-btyport     # or btyport-fcitx
```

Restart the input method after installation: `ibus restart` (IBus) or `fcitx5 -r -d` (Fcitx5). Subsequent updates use `sudo apt update && sudo apt upgrade`.

## Maintainer Setup

1. **Pages repository (`btyport-apt`)**: Public repo with `gh-pages` branch and GitHub Pages configured to serve `gh-pages` `/root`. If renamed, update this README, `BASE_URL` in [`build-repo.sh`](build-repo.sh), `PUBLIC_REPO` in [`.github/workflows/apt-repo.yml`](../../.github/workflows/apt-repo.yml), and the user `sources.list` URL.
2. **GPG signing key** (dedicated signing key; passphrase optional):
   ```bash
   gpg --quick-generate-key "BTyPort APT Repo <280325641+DaoHeYan@users.noreply.github.com>" rsa4096 sign never
   gpg --list-secret-keys --keyid-format=long
   gpg --armor --export-secret-keys <KEYID>
   ```
3. **Fine-grained PAT**: Resource owner `DaoHeYan`, scoped only to `btyport-apt`, permission **Contents: Read and write**.
4. **Actions Secrets** (in `DaoHeYan/BTyPort` -> Settings -> Secrets and variables -> Actions):

| Secret | Value |
| --- | --- |
| `APT_GPG_PRIVATE_KEY` | Full armored private key (including `BEGIN`/`END` lines) |
| `APT_GPG_PASSPHRASE` | Optional; omit if the key has no passphrase |
| `APT_PUBLISH_TOKEN` | Fine-grained PAT from step 3 |

5. **Triggers**: Runs automatically on new GitHub Releases, or manually via **Actions -> Publish APT repo to Pages -> Run workflow**.

## Local Testing (`build-repo.sh`)

Test unsigned index generation locally:

```bash
mkdir -p /tmp/debs && cp path/to/*.deb /tmp/debs/
bash linux/apt-repo/build-repo.sh /tmp/debs /tmp/repo
```

Inspect `/tmp/repo/dists/stable/Release` and `/tmp/repo/dists/stable/main/binary-amd64/Packages`.

## Scope & Limitations

- Publishes `binary-amd64` only. `ibus-btyport` (`Architecture: all`) is indexed under `binary-amd64` for `amd64` hosts; add `arm64` metadata separately if needed later.
- Guarantees upgrades via CLI `apt upgrade`; Snap App Center GUI updates depend on its APT backend and are not guaranteed.
