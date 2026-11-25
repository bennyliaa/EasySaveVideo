# Mozilla GeckoView 153 & SnakeYAML 2.2 License Review

Scope: Unmodified official Mozilla Maven binary `org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159` and Maven Central transitive dependency `org.yaml:snakeyaml:2.2`, replacing `androidx.webkit:webkit:1.17.1`. All remaining 94 runtime artifacts keep their existing hashes and reviewed versions.

## Artifact Results

| Runtime artifact | SHA-256 | License and scope |
|---|---|---|
| `geckoview-arm64-v8a-153.0.20260810162159.aar` | `0a80156748a8565604e55466b40056e642bcdd45fb8eed9dc206f7b86c9aae5e` | Mozilla Public License 2.0 (MPL-2.0) |
| `snakeyaml-2.2.jar` | `1467931448a0817696ae2805b7b8b20bfb082652bf9c4efaed528930dc49389b` | Apache License 2.0 |

## Dependency Scope Control

- `org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159` excludes `org.jetbrains.kotlin`, `androidx.annotation`, `androidx.collection`, `androidx.core`, `androidx.lifecycle`, `androidx.media3` (all satisfied by existing reviewed versions in `third_party/admitted-runtime.tsv`), and `com.google.android.gms` (`play-services-fido`, avoiding proprietary GMS SDK binaries).
- Bytecode inspection confirms GeckoView AndroidX references exist in `androidx.core:1.15.0` and `androidx.lifecycle:2.8.7`.

## Distribution Obligations

1. Bundle `assets/third-party-notices.txt` with Mozilla Public License 2.0 text (see `MPL-2.0.txt`), GeckoView source reference (`https://hg.mozilla.org/releases/mozilla-release/rev/b00bde68873aedb80bea5c3ff8eba8344b50d3b4`), and SnakeYAML Apache-2.0 notice.
2. MPL-2.0 is file-level weak copyleft: unmodified Covered Software (`geckoview-arm64-v8a`) remains available at upstream Mozilla Mercurial source URL, while EasySaveVideo Kotlin application files in the Larger Work retain their existing licensing.
