# StoreFront Descriptions (`stonyperms-java`)

Auto-generated, storefront-ready Markdown descriptions for each Java variant (both unified multi-loader listings and standalone per-platform descriptions) using pure GitHub-Flavored Markdown (no raw HTML wrappers) and absolute HTTPS PNG banners + dynamic Shields.io badges.

| Variant | Description File | Recommended Storefronts | Project Icon (`512x512` PNG) | Banner (`1200x320` PNG) |
| :--- | :--- | :--- | :--- | :--- |
| **StonyPerms Mods** *(Fabric / Quilt + NeoForge)* | [`mods.md`](mods.md) | CurseForge (`Mods`), Modrinth | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-mods.png`](../assets/storefront-banner-mods.png) |
| **StonyPerms Plugins** *(Paper / Folia + Velocity)* | [`hangar.md`](hangar.md) | Hangar (`Paper`, `Folia`, `Velocity`), Modrinth | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-hangar.png`](../assets/storefront-banner-hangar.png) |
| **StonyPerms Paper** | [`paper.md`](paper.md) | CurseForge (`Bukkit Plugins`), Modrinth | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-paper.png`](../assets/storefront-banner-paper.png) |
| **StonyPerms Velocity** | [`velocity.md`](velocity.md) | Standalone Velocity listings | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-velocity.png`](../assets/storefront-banner-velocity.png) |
| **StonyPerms Fabric** | [`fabric.md`](fabric.md) | Standalone Fabric/Quilt listings | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-fabric.png`](../assets/storefront-banner-fabric.png) |
| **StonyPerms NeoForge** | [`neoforge.md`](neoforge.md) | Standalone NeoForge listings | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-neoforge.png`](../assets/storefront-banner-neoforge.png) |

## Format Notes

- **Descriptions:** Copy the contents of the matching `.md` file directly into CurseForge, Hangar, or Modrinth's Markdown description editor (`mods.md` for CurseForge Mods, `paper.md` for CurseForge Bukkit Plugins, `hangar.md` for unified Hangar Paper/Folia + Velocity).
- **Platform tags:** Publish **StonyPerms Paper** with the `Paper` and `Folia` platform tags (Hangar supports both; CurseForge Bukkit Plugins uses the Bukkit MC version). Publish **StonyPerms Fabric** with the `Fabric` and `Quilt` platform tags (standard Fabric mod jar loaded natively by Quilt Loader with Fabric API).
- **Images:** Uses `PNG` banners hosted from `raw.githubusercontent.com` plus `img.shields.io` dynamic release/platform badges so images render reliably without raw HTML width hacks. Upload [`docs/assets/storefront-icon-curseforge.png`](../assets/storefront-icon-curseforge.png) (**exactly `400x400` PNG**) as the CurseForge project avatar; CurseForge requires exactly 400×400 and advises against WebP. Upload [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) (`512x512` PNG) for Hangar, Modrinth, and other storefronts.
- **Auto-updated:** Regenerated from `core/build.gradle.kts`, `paper/build.gradle.kts`, `fabric/build.gradle.kts`, `neoforge/build.gradle.kts`, and `velocity/build.gradle.kts` by `./scripts/generate-storefronts.sh` and verified in CI (`--check`) plus `.github/workflows/storefront-sync.yml`.
