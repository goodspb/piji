# Releasing

A release is driven by a tag. Pushing `v<version>` runs [`.github/workflows/release.yml`](../.github/workflows/release.yml),
which:

1. builds the native binary on each platform and the JVM distribution, with the version from the tag;
2. publishes `piji-ai`, `piji-agent`, `piji-session` and `piji-coding-agent` to `build/staging-deploy` and runs
   [`scripts/consumer-check.sh`](../scripts/consumer-check.sh) against them, which builds two of the examples on the
   staged `piji-agent` and `piji-session`;
3. runs JReleaser ([`jreleaser.yml`](../jreleaser.yml)), which signs the libraries and uploads them to Maven
   Central, then creates the GitHub release and updates the Homebrew formula.

Maven Central publishes the upload once it passes its checks. A rejected upload stops the release before the
GitHub release is created. A version on Maven Central can never be changed or removed, so a failed release
after the upload needs a new version.

Between releases, `gradle.properties` holds the next version with `-SNAPSHOT`. Release builds take their version
from the tag instead.

## One-time setup

### Maven Central

1. Sign in to the [Central Portal](https://central.sonatype.com/) and add the namespace `com.goodspb`. The portal
   gives a verification key: add it to the `goodspb.com` DNS zone as a TXT record, then verify the namespace.
2. Under *View Account*, generate a user token. Its username and password go into the
   `JRELEASER_MAVENCENTRAL_USERNAME` and `JRELEASER_MAVENCENTRAL_PASSWORD` secrets.

### Signing key

Maven Central requires every file to be signed, and checks the signature against public key servers.

```sh
gpg --quick-generate-key "goodspb <address>" ed25519 sign 2y   # asks for a passphrase
gpg --list-secret-keys --keyid-format long                     # note the key id
gpg --keyserver keys.openpgp.org --send-keys <key-id>
```

keys.openpgp.org sends a mail to the key's address; confirm it, or the key stays unsearchable and Maven Central
rejects the upload. Keep a backup of the secret key.

### Secrets

```sh
gh secret set JRELEASER_MAVENCENTRAL_USERNAME -R goodspb/piji
gh secret set JRELEASER_MAVENCENTRAL_PASSWORD -R goodspb/piji
gpg --armor --export <key-id> | gh secret set JRELEASER_GPG_PUBLIC_KEY -R goodspb/piji
gpg --armor --export-secret-keys <key-id> | gh secret set JRELEASER_GPG_SECRET_KEY -R goodspb/piji
gh secret set JRELEASER_GPG_PASSPHRASE -R goodspb/piji
```

`HOMEBREW_TAP_TOKEN`, a token that can push to `goodspb/homebrew-tap`, is needed too.

## Checking before a release

Stage the libraries and use them from a project outside this build:

```sh
rm -rf build/staging-deploy
./gradlew -Pversion=0.2.0 publishMavenPublicationToStagingRepository
scripts/consumer-check.sh 0.2.0 staging
```

With the [JReleaser CLI](https://jreleaser.org/guide/latest/install.html) installed, a dry run signs the staged
files and checks them against the Maven Central rules without uploading anything. It needs the signing key and
some value for every secret:

```sh
mkdir -p build/release && for p in osx-aarch_64 linux-x86_64 linux-aarch_64 jvm; do touch build/release/piji-0.2.0-$p.zip; done
JRELEASER_PROJECT_VERSION=0.2.0 JRELEASER_GITHUB_TOKEN=x JRELEASER_MAVENCENTRAL_USERNAME=x \
JRELEASER_MAVENCENTRAL_PASSWORD=x JRELEASER_GPG_PASSPHRASE=... \
JRELEASER_GPG_PUBLIC_KEY="$(gpg --armor --export <key-id>)" \
JRELEASER_GPG_SECRET_KEY="$(gpg --armor --export-secret-keys <key-id>)" \
jreleaser deploy --dry-run
```

## Releasing

```sh
git tag v0.2.0
git push origin v0.2.0
```

Then:

1. Watch the workflow. If it fails before the deploy step, fix the problem, delete the tag
   (`git push origin :v0.2.0`) and push it again.
2. When Maven Central has synced, usually within half an hour, check the published libraries:
   `scripts/consumer-check.sh 0.2.0 central`.
3. Set `gradle.properties` to the next version, such as `0.3.0-SNAPSHOT`.
