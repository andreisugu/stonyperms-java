# StoreFront Descriptions (`stonyperms-java`)

Auto-generated, storefront-ready Markdown descriptions for each Java variant using pure GitHub-Flavored Markdown (no raw HTML wrappers) and absolute HTTPS PNG banners + dynamic Shields.io badges.

| Variant | Description File | Recommended Storefronts | Project Icon (`512x512` PNG) | Banner (`1200x320` PNG) |
| :--- | :--- | :--- | :--- | :--- |
| **StonyPerms Velocity** | [`velocity.md`](velocity.md) | Modrinth, Hangar, CurseForge | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-velocity.png`](../assets/storefront-banner-velocity.png) |
| **StonyPerms Paper** | [`paper.md`](paper.md) | Modrinth, Hangar, CurseForge | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-paper.png`](../assets/storefront-banner-paper.png) |
| **StonyPerms Fabric** | [`fabric.md`](fabric.md) | Modrinth, CurseForge | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-fabric.png`](../assets/storefront-banner-fabric.png) |
| **StonyPerms NeoForge** | [`neoforge.md`](neoforge.md) | Modrinth, CurseForge | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-neoforge.png`](../assets/storefront-banner-neoforge.png) |

## Format Notes

- **Descriptions:** Copy the contents of the variant's `.md` file directly into Modrinth, Hangar, or CurseForge's Markdown description editor.
- **Platform tags:** Publish **StonyPerms Paper** with the `Paper` and `Folia` platform tags (Hangar supports both; Modrinth/CurseForge use the Paper/Folia loaders). Publish **StonyPerms Fabric** with the `Fabric` and `Quilt` platform tags (standard Fabric mod jar loaded natively by Quilt Loader with Fabric API).
- **Images:** Uses `PNG` banners hosted from `raw.githubusercontent.com` plus `img.shields.io` dynamic release/platform badges so images render reliably without raw HTML width hacks. Upload [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) (`512x512` PNG) as each project's storefront icon/avatar (meets CurseForge's >=400x400 PNG requirement as well as Modrinth and Hangar).
- **Auto-updated:** Regenerated from `core/build.gradle.kts`, `paper/build.gradle.kts`, `fabric/build.gradle.kts`, `neoforge/build.gradle.kts`, and `velocity/build.gradle.kts` by `./scripts/generate-storefronts.sh` and verified in CI (`--check`) plus `.github/workflows/storefront-sync.yml`.
