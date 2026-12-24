use std::collections::BTreeMap;
use std::sync::Arc;

use hacbox_platform::{
    DesktopTarget, classify_desktop_asset_key, compare_semver, is_prerelease_tag,
};
use serde::Deserialize;

use crate::models::{
    DesktopReleaseInfo, GITHUB_RELEASES_API_URL, GITHUB_RELEASES_URL, ReleaseAssetInfo,
    STATIC_FEED_SCHEMA_VERSION,
};
use crate::network::{
    CancelToken, NetworkTimings, UpdateNetError, UpdateTransport, fetch_update_metadata,
};
use crate::trust::{
    is_trusted_release_download_url, is_trusted_release_html_url, normalize_sha256,
    parse_sha256_for_asset,
};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StaticFeedAsset {
    #[serde(default)]
    asset_id: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    size: Option<u64>,
    #[serde(default)]
    download_url: Option<String>,
    #[serde(default)]
    sha256: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StaticDesktopRelease {
    #[serde(default)]
    tag: Option<String>,
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    sing_box_version: Option<String>,
    #[serde(default)]
    published_at: Option<String>,
    #[serde(default)]
    prerelease: Option<bool>,
    #[serde(default)]
    release_notes: Option<String>,
    #[serde(default)]
    html_url: Option<String>,
    #[serde(default)]
    assets: Option<BTreeMap<String, StaticFeedAsset>>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StaticUpdateFeed {
    #[serde(default)]
    schema_version: Option<u32>,
    #[serde(default)]
    desktop: Option<BTreeMap<String, StaticDesktopRelease>>,
}

#[derive(Debug, Deserialize)]
pub struct RawGitHubAsset {
    #[serde(default)]
    pub id: Option<serde_json::Value>,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub size: Option<u64>,
    #[serde(default)]
    pub browser_download_url: Option<String>,
    #[serde(default)]
    pub digest: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct RawGitHubRelease {
    #[serde(default)]
    pub tag_name: Option<String>,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default)]
    pub draft: Option<bool>,
    #[serde(default)]
    pub prerelease: Option<bool>,
    #[serde(default)]
    pub published_at: Option<String>,
    #[serde(default)]
    pub html_url: Option<String>,
    #[serde(default)]
    pub assets: Option<Vec<RawGitHubAsset>>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DesktopReleaseMetaEntry {
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    sha256: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DesktopReleaseMetaJson {
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    sing_box_version: Option<String>,
    #[serde(default)]
    assets: Option<BTreeMap<String, DesktopReleaseMetaEntry>>,
}

/// Selects `(update_asset, installer_asset)` for the given desktop target using default priority.
pub fn select_assets_for_target(
    target: DesktopTarget,
    assets: &BTreeMap<String, ReleaseAssetInfo>,
) -> (Option<ReleaseAssetInfo>, Option<ReleaseAssetInfo>) {
    select_assets_for_target_with_preference(target, assets, &[])
}

/// Selects `(update_asset, installer_asset)` honoring an explicit `preferred_update_keys` order
/// (e.g. `["linux-x64-deb", ...]` for Linux `.deb` installs or `["linux-x64-tar.gz", ...]` for
/// portable `.tar.gz` installs) before falling back to the target's default order.
pub fn select_assets_for_target_with_preference(
    target: DesktopTarget,
    assets: &BTreeMap<String, ReleaseAssetInfo>,
    preferred_update_keys: &[String],
) -> (Option<ReleaseAssetInfo>, Option<ReleaseAssetInfo>) {
    let preferred_update = preferred_update_keys
        .iter()
        .find_map(|key| assets.get(key).cloned());
    let (default_update, installer) = match target {
        DesktopTarget::Win32X64 => {
            let zip = assets.get("win32-x64-zip").cloned();
            let msi = assets.get("win32-x64-msi").cloned();
            (zip.clone().or_else(|| msi.clone()), msi.or(zip))
        }
        DesktopTarget::LinuxX64 => {
            let appimage = assets.get("linux-x64-appimage").cloned();
            let deb = assets.get("linux-x64-deb").cloned();
            let targz = assets.get("linux-x64-tar.gz").cloned();
            let update = appimage
                .clone()
                .or_else(|| deb.clone())
                .or_else(|| targz.clone());
            let installer = deb.or(appimage).or(targz);
            (update, installer)
        }
        DesktopTarget::LinuxArm64 => {
            let appimage = assets.get("linux-arm64-appimage").cloned();
            let deb = assets.get("linux-arm64-deb").cloned();
            let targz = assets.get("linux-arm64-tar.gz").cloned();
            let update = appimage
                .clone()
                .or_else(|| deb.clone())
                .or_else(|| targz.clone());
            let installer = deb.or(appimage).or(targz);
            (update, installer)
        }
        DesktopTarget::MacOsArm64 => {
            let zip = assets.get("darwin-arm64-zip").cloned();
            let dmg = assets.get("darwin-arm64-dmg").cloned();
            (zip.clone().or_else(|| dmg.clone()), dmg.or(zip))
        }
        DesktopTarget::MacOsX64 => {
            let zip = assets.get("darwin-x64-zip").cloned();
            let dmg = assets.get("darwin-x64-dmg").cloned();
            (zip.clone().or_else(|| dmg.clone()), dmg.or(zip))
        }
    };
    (preferred_update.or(default_update), installer)
}

pub fn decode_static_feed(
    text: &str,
    target: DesktopTarget,
    allow_loopback_feed_url: Option<&str>,
) -> Result<DesktopReleaseInfo, UpdateNetError> {
    decode_static_feed_with_preference(text, target, allow_loopback_feed_url, &[])
}

pub fn decode_static_feed_with_preference(
    text: &str,
    target: DesktopTarget,
    allow_loopback_feed_url: Option<&str>,
    preferred_update_keys: &[String],
) -> Result<DesktopReleaseInfo, UpdateNetError> {
    let feed: StaticUpdateFeed = serde_json::from_str(text)
        .map_err(|_| UpdateNetError::Transport("更新清单格式无效".into()))?;
    if feed.schema_version != Some(STATIC_FEED_SCHEMA_VERSION) {
        return Err(UpdateNetError::Transport("不支持的更新清单版本".into()));
    }
    let entry = feed
        .desktop
        .as_ref()
        .and_then(|d| d.get(target.feed_key()))
        .ok_or_else(|| UpdateNetError::Transport("更新清单缺少当前平台信息".into()))?;

    let tag = entry.tag.as_deref().unwrap_or("").trim().to_string();
    let version = entry
        .version
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            tag.strip_prefix('v')
                .or_else(|| tag.strip_prefix('V'))
                .unwrap_or(&tag)
                .to_string()
        });
    if tag.is_empty() || version.is_empty() {
        return Err(UpdateNetError::Transport("更新清单缺少版本号".into()));
    }
    if entry.prerelease.unwrap_or(false) || is_prerelease_tag(&tag) || is_prerelease_tag(&version) {
        return Err(UpdateNetError::Transport(
            "稳定更新通道不接受预发布版本".into(),
        ));
    }

    let mut classified: BTreeMap<String, ReleaseAssetInfo> = BTreeMap::new();
    if let Some(raw_assets) = &entry.assets {
        for (raw_key, item) in raw_assets {
            let name = item.name.as_deref().unwrap_or("").trim().to_string();
            let key = classify_desktop_asset_key(&name);
            let download_url = item
                .download_url
                .as_deref()
                .unwrap_or("")
                .trim()
                .to_string();
            let sha256 = normalize_sha256(item.sha256.as_deref());
            if name.is_empty() || key != Some(raw_key.as_str()) {
                return Err(UpdateNetError::Transport("更新清单资产类型无效".into()));
            }
            if sha256.is_empty()
                || !is_trusted_release_download_url(&download_url, allow_loopback_feed_url)
            {
                return Err(UpdateNetError::Transport("更新清单资产校验失败".into()));
            }
            classified
                .entry(raw_key.clone())
                .or_insert(ReleaseAssetInfo {
                    asset_id: item.asset_id.clone().unwrap_or_default(),
                    name,
                    size: item.size.unwrap_or(0),
                    download_url,
                    sha256,
                });
        }
    }

    let (update_asset, installer_asset) =
        select_assets_for_target_with_preference(target, &classified, preferred_update_keys);
    if update_asset.as_ref().is_none_or(|a| a.sha256.is_empty()) {
        return Err(UpdateNetError::Transport(
            "更新清单缺少可验证的安装包".into(),
        ));
    }
    let html_url = entry
        .html_url
        .as_deref()
        .filter(|u| is_trusted_release_html_url(u))
        .map(|u| u.trim().to_string())
        .unwrap_or_else(|| GITHUB_RELEASES_URL.to_string());

    Ok(DesktopReleaseInfo {
        latest_tag: tag,
        latest_version: version,
        sing_box_version: entry.sing_box_version.clone().unwrap_or_default(),
        published_at: entry.published_at.clone().unwrap_or_default(),
        prerelease: false,
        release_notes: entry.release_notes.clone().unwrap_or_default(),
        html_url,
        update_asset,
        installer_asset,
    })
}

pub fn decode_github_releases(text: &str) -> Result<Vec<RawGitHubRelease>, UpdateNetError> {
    let releases: Vec<RawGitHubRelease> = serde_json::from_str(text)
        .map_err(|_| UpdateNetError::Transport("GitHub Releases 响应格式无效".into()))?;
    for release in &releases {
        if release.draft.unwrap_or(false) {
            continue;
        }
        if release
            .tag_name
            .as_deref()
            .map(str::trim)
            .is_none_or(str::is_empty)
        {
            return Err(UpdateNetError::Transport(
                "GitHub Releases 缺少版本号".into(),
            ));
        }
        if let Some(assets) = &release.assets {
            for asset in assets {
                if asset
                    .name
                    .as_deref()
                    .map(str::trim)
                    .is_none_or(str::is_empty)
                    || asset
                        .browser_download_url
                        .as_deref()
                        .map(str::trim)
                        .is_none_or(str::is_empty)
                {
                    return Err(UpdateNetError::Transport(
                        "GitHub Releases 资源信息不完整".into(),
                    ));
                }
            }
        }
    }
    Ok(releases)
}

pub fn fetch_from_github_api(
    transport: &Arc<dyn UpdateTransport>,
    api_url: &str,
    headers: &BTreeMap<String, String>,
    proxy_port: u16,
    target: DesktopTarget,
    cancel: &CancelToken,
    timings: NetworkTimings,
) -> Result<Option<DesktopReleaseInfo>, UpdateNetError> {
    fetch_from_github_api_with_preference(
        transport,
        api_url,
        headers,
        proxy_port,
        target,
        &[],
        cancel,
        timings,
    )
}

#[allow(clippy::too_many_arguments)]
pub fn fetch_from_github_api_with_preference(
    transport: &Arc<dyn UpdateTransport>,
    api_url: &str,
    headers: &BTreeMap<String, String>,
    proxy_port: u16,
    target: DesktopTarget,
    preferred_update_keys: &[String],
    cancel: &CancelToken,
    timings: NetworkTimings,
) -> Result<Option<DesktopReleaseInfo>, UpdateNetError> {
    let mut api_headers = headers.clone();
    api_headers.insert("Accept".into(), "application/vnd.github+json".into());
    api_headers.insert("X-GitHub-Api-Version".into(), "2022-11-28".into());

    let raw_list = fetch_update_metadata(
        transport,
        api_url,
        &api_headers,
        proxy_port,
        cancel,
        timings,
        decode_github_releases,
    )?;

    let allow_loopback = if api_url != GITHUB_RELEASES_API_URL {
        Some(api_url)
    } else {
        None
    };

    let mut published: Vec<&RawGitHubRelease> = raw_list
        .iter()
        .filter(|r| {
            !r.draft.unwrap_or(false)
                && !r.prerelease.unwrap_or(false)
                && !is_prerelease_tag(r.tag_name.as_deref().unwrap_or(""))
        })
        .collect();
    published.sort_by(|a, b| {
        let ta = a.tag_name.as_deref().unwrap_or("");
        let tb = b.tag_name.as_deref().unwrap_or("");
        compare_semver(tb, ta).then_with(|| {
            b.published_at
                .as_deref()
                .unwrap_or("")
                .cmp(a.published_at.as_deref().unwrap_or(""))
        })
    });

    let prefix = target.asset_prefix();
    let chosen = published
        .iter()
        .copied()
        .find(|r| {
            r.assets.as_deref().unwrap_or(&[]).iter().any(|a| {
                classify_desktop_asset_key(a.name.as_deref().unwrap_or(""))
                    .is_some_and(|k| k.starts_with(prefix))
                    && a.browser_download_url
                        .as_deref()
                        .is_some_and(|u| is_trusted_release_download_url(u, allow_loopback))
            })
        })
        .or_else(|| {
            published.iter().copied().find(|r| {
                r.assets.as_deref().unwrap_or(&[]).iter().any(|a| {
                    classify_desktop_asset_key(a.name.as_deref().unwrap_or("")).is_some()
                        && a.browser_download_url
                            .as_deref()
                            .is_some_and(|u| is_trusted_release_download_url(u, allow_loopback))
                })
            })
        })
        .or_else(|| published.first().copied());

    let Some(chosen) = chosen else {
        return Ok(None);
    };
    let tag = chosen.tag_name.as_deref().unwrap_or("").trim().to_string();
    if tag.is_empty() {
        return Ok(None);
    }

    let assets = chosen.assets.as_deref().unwrap_or(&[]);
    let meta_asset = assets.iter().find(|a| {
        a.name
            .as_deref()
            .is_some_and(|n| n.eq_ignore_ascii_case("desktop-release-meta.json"))
    });
    let sha_asset = assets.iter().find(|a| {
        a.name
            .as_deref()
            .is_some_and(|n| n.eq_ignore_ascii_case("sha256sums-desktop.txt"))
    });

    let mut classified: BTreeMap<String, ReleaseAssetInfo> = BTreeMap::new();
    for a in assets {
        let name = a.name.as_deref().unwrap_or("").to_string();
        let Some(key) = classify_desktop_asset_key(&name) else {
            continue;
        };
        let download_url = a.browser_download_url.as_deref().unwrap_or("").to_string();
        if download_url.is_empty()
            || !is_trusted_release_download_url(&download_url, allow_loopback)
            || classified.contains_key(key)
        {
            continue;
        }
        let asset_id = match &a.id {
            Some(serde_json::Value::String(s)) => s.clone(),
            Some(serde_json::Value::Number(n)) => n.to_string(),
            _ => String::new(),
        };
        classified.insert(
            key.to_string(),
            ReleaseAssetInfo {
                asset_id,
                name,
                size: a.size.unwrap_or(0),
                download_url,
                sha256: normalize_sha256(a.digest.as_deref()),
            },
        );
    }

    let (mut update_asset, mut installer_asset) =
        select_assets_for_target_with_preference(target, &classified, preferred_update_keys);

    let manifest_sha = |meta: &DesktopReleaseMetaJson, asset: &ReleaseAssetInfo| -> String {
        let Some(key) = classify_desktop_asset_key(&asset.name) else {
            return String::new();
        };
        let Some(entry) = meta.assets.as_ref().and_then(|m| m.get(key)) else {
            return String::new();
        };
        if entry
            .name
            .as_deref()
            .is_none_or(|n| n.is_empty() || n == asset.name)
        {
            normalize_sha256(entry.sha256.as_deref())
        } else {
            String::new()
        }
    };

    let has_sha_asset = sha_asset.is_some();
    let update_asset_clone = update_asset.clone();
    let desk_meta = if let Some(ma) = meta_asset {
        let url = ma
            .browser_download_url
            .as_deref()
            .filter(|s| !s.is_empty() && is_trusted_release_download_url(s, allow_loopback))
            .ok_or_else(|| {
                UpdateNetError::Transport("desktop-release-meta.json 下载地址不受信任或缺失".into())
            })?;
        let meta = fetch_update_metadata(
            transport,
            url,
            headers,
            proxy_port,
            cancel,
            timings,
            move |text| {
                let parsed: DesktopReleaseMetaJson = serde_json::from_str(text)
                    .map_err(|_| UpdateNetError::Transport("更新版本信息格式无效".into()))?;
                if parsed
                    .version
                    .as_deref()
                    .map(str::trim)
                    .is_none_or(str::is_empty)
                {
                    return Err(UpdateNetError::Transport("更新版本信息不完整".into()));
                }
                if let Some(ref ua) = update_asset_clone
                    && ua.sha256.is_empty()
                    && !has_sha_asset
                    && manifest_sha(&parsed, ua).is_empty()
                {
                    return Err(UpdateNetError::Transport(
                        "未找到对应更新包的 SHA-256".into(),
                    ));
                }
                Ok(parsed)
            },
        )
        .map_err(|err| {
            if err.is_cancelled() {
                err
            } else {
                UpdateNetError::Transport(format!(
                    "无法读取 desktop-release-meta.json，请重新检查更新: {err}"
                ))
            }
        })?;
        Some(meta)
    } else {
        None
    };

    if let Some(ref meta) = desk_meta {
        for asset in classified.values_mut() {
            if asset.sha256.is_empty() {
                asset.sha256 = manifest_sha(meta, asset);
            }
        }
        let refreshed =
            select_assets_for_target_with_preference(target, &classified, preferred_update_keys);
        update_asset = refreshed.0;
        installer_asset = refreshed.1;
    }

    if let Some(ref ua) = update_asset
        && ua.sha256.is_empty()
    {
        if let Some(sa) = sha_asset {
            let url = sa
                .browser_download_url
                .as_deref()
                .filter(|s| !s.is_empty() && is_trusted_release_download_url(s, allow_loopback))
                .ok_or_else(|| {
                    UpdateNetError::Transport(
                        "SHA256SUMS-desktop.txt 下载地址不受信任或缺失".into(),
                    )
                })?;
            let target_name = ua.name.clone();
            let sums = fetch_update_metadata(
                transport,
                url,
                headers,
                proxy_port,
                cancel,
                timings,
                move |text| {
                    if parse_sha256_for_asset(text, &target_name).is_empty() {
                        return Err(UpdateNetError::Transport(
                            "未找到对应更新包的 SHA-256".into(),
                        ));
                    }
                    Ok(text.to_string())
                },
            )
            .map_err(|err| {
                if err.is_cancelled() {
                    err
                } else {
                    UpdateNetError::Transport(format!(
                        "无法读取 SHA256SUMS-desktop.txt，请重新检查更新: {err}"
                    ))
                }
            })?;
            for asset in classified.values_mut() {
                if asset.sha256.is_empty() {
                    asset.sha256 = parse_sha256_for_asset(&sums, &asset.name);
                }
            }
            let refreshed = select_assets_for_target_with_preference(
                target,
                &classified,
                preferred_update_keys,
            );
            update_asset = refreshed.0;
            installer_asset = refreshed.1;
        } else if meta_asset.is_some()
            || assets
                .iter()
                .any(|a| a.name.as_deref() == Some(ua.name.as_str()) && a.digest.is_some())
        {
            return Err(UpdateNetError::Transport(
                "更新包 SHA-256 校验信息无效，请重新检查更新".into(),
            ));
        }
    }

    let latest_version = desk_meta
        .as_ref()
        .and_then(|m| m.version.as_deref())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            tag.strip_prefix('v')
                .or_else(|| tag.strip_prefix('V'))
                .unwrap_or(&tag)
                .to_string()
        });

    Ok(Some(DesktopReleaseInfo {
        latest_tag: tag,
        latest_version,
        sing_box_version: desk_meta
            .and_then(|m| m.sing_box_version)
            .unwrap_or_default(),
        published_at: chosen.published_at.clone().unwrap_or_default(),
        prerelease: false,
        release_notes: chosen.body.clone().unwrap_or_default(),
        html_url: chosen
            .html_url
            .clone()
            .filter(|s| is_trusted_release_html_url(s))
            .unwrap_or_else(|| GITHUB_RELEASES_URL.to_string()),
        update_asset,
        installer_asset,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn linux_preference_selects_matching_deb_targz_or_appimage_asset() {
        let mut assets = BTreeMap::new();
        for (k, name) in [
            ("linux-x64-appimage", "HacBox-v0.3.1-linux-x64.AppImage"),
            ("linux-x64-deb", "HacBox-v0.3.1-linux-x64.deb"),
            ("linux-x64-tar.gz", "HacBox-v0.3.1-linux-x64.tar.gz"),
        ] {
            assets.insert(
                k.to_string(),
                ReleaseAssetInfo {
                    name: name.to_string(),
                    sha256: "a".repeat(64),
                    download_url: format!(
                        "https://github.com/hacrubin/HacBox/releases/download/v0.3.1/{name}"
                    ),
                    ..Default::default()
                },
            );
        }

        // Default prefers AppImage
        let (def_upd, _) = select_assets_for_target(DesktopTarget::LinuxX64, &assets);
        assert_eq!(def_upd.unwrap().name, "HacBox-v0.3.1-linux-x64.AppImage");

        // .deb installation prefers linux-x64-deb
        let (deb_upd, _) = select_assets_for_target_with_preference(
            DesktopTarget::LinuxX64,
            &assets,
            &["linux-x64-deb".into(), "linux-x64-appimage".into()],
        );
        assert_eq!(deb_upd.unwrap().name, "HacBox-v0.3.1-linux-x64.deb");

        // .tar.gz installation prefers linux-x64-tar.gz
        let (tgz_upd, _) = select_assets_for_target_with_preference(
            DesktopTarget::LinuxX64,
            &assets,
            &["linux-x64-tar.gz".into(), "linux-x64-appimage".into()],
        );
        assert_eq!(tgz_upd.unwrap().name, "HacBox-v0.3.1-linux-x64.tar.gz");
    }
}
