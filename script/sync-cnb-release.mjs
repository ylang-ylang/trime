#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 ylang-ylang
// SPDX-License-Identifier: GPL-3.0-or-later
//
// Zero-dependency Node 22+ ESM script to sync a signed Trime APK + CNB-targeted
// update-manifest.json to a CNB (cnb.cool) release repository using the verified
// 4-step api.cnb.cool OpenAPI contract.

import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

export const DEFAULT_CNB_REPO = "csylang/trime-releases";
export const DEFAULT_MANIFEST_NAME = "update-manifest.json";
export const DEFAULT_CNB_API_BASE = "https://api.cnb.cool";
export const DEFAULT_CNB_WEB_BASE = "https://cnb.cool";
export const CNB_ACCEPT_HEADER = "application/vnd.cnb.api+json";
export const DEFAULT_VERIFY_RETRY_DELAYS_MS = [2000, 4000];

const defaultSleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export function sanitizeUrlForLog(rawUrl) {
  try {
    const parsed = new URL(String(rawUrl));
    return `${parsed.origin}${parsed.pathname}`;
  } catch {
    return String(rawUrl || "").split("?")[0].split("#")[0];
  }
}

export function appendTtlZero(verifyUrl) {
  const raw = String(verifyUrl || "").trim();
  if (!raw) {
    throw new Error("CNB asset upload returned empty verify_url");
  }
  const parsed = new URL(raw);
  if (!parsed.searchParams.has("ttl")) {
    return `${raw}${raw.includes("?") ? "&" : "?"}ttl=0`;
  }
  return raw;
}

export function resolveCnbToken({ token = "", tokenFile = "", env = process.env } = {}) {
  const direct = String(token || "").trim();
  if (direct) return direct;

  const cleanFile = String(tokenFile || "").trim();
  if (cleanFile) {
    const raw = fs.readFileSync(cleanFile, "utf8").trim();
    if (!raw) {
      throw new Error(`CNB token file is empty: ${cleanFile}`);
    }
    if (raw.startsWith("{")) {
      let parsed;
      try {
        parsed = JSON.parse(raw);
      } catch {
        throw new Error(`CNB token file contains invalid JSON: ${cleanFile}`);
      }
      const fromJson =
        parsed && typeof parsed === "object" && !Array.isArray(parsed) && typeof parsed.token === "string"
          ? parsed.token.trim()
          : "";
      if (!fromJson) {
        throw new Error(`CNB token JSON file is missing a non-empty "token" field: ${cleanFile}`);
      }
      return fromJson;
    }
    return raw;
  }

  return String(env?.CNB_RELEASES_TOKEN || "").trim();
}

export function buildCnbUpdateManifest(
  githubManifest,
  { repo = DEFAULT_CNB_REPO, tag, apkFilename, webBase = DEFAULT_CNB_WEB_BASE } = {},
) {
  if (!githubManifest || typeof githubManifest !== "object" || Array.isArray(githubManifest)) {
    throw new Error("buildCnbUpdateManifest requires a parsed update-manifest.json object");
  }
  const cleanRepo = String(repo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanTag = String(tag || "").trim();
  const cleanApk = String(apkFilename || githubManifest.apkName || "").trim();
  const cleanWebBase = String(webBase || DEFAULT_CNB_WEB_BASE).trim().replace(/\/+$/, "");

  if (!cleanRepo) throw new Error("CNB repo is required");
  if (!cleanTag) throw new Error("Release tag is required");
  if (!cleanApk) throw new Error("APK filename is required");

  const cnbApkUrl = `${cleanWebBase}/${cleanRepo}/-/releases/download/${encodeURIComponent(cleanTag)}/${encodeURIComponent(cleanApk)}`;

  const originalApkUrl =
    typeof githubManifest.apkUrl === "string" ? githubManifest.apkUrl.trim() : "";
  const existingMirrors = Array.isArray(githubManifest.mirrorUrls)
    ? githubManifest.mirrorUrls
        .map((url) => (typeof url === "string" ? url.trim() : ""))
        .filter(Boolean)
    : [];

  const mirrorUrls = [];
  for (const candidate of [originalApkUrl, ...existingMirrors]) {
    if (!candidate || candidate === cnbApkUrl) continue;
    if (!mirrorUrls.includes(candidate)) {
      mirrorUrls.push(candidate);
    }
  }

  const next = {
    ...githubManifest,
    apkUrl: cnbApkUrl,
    mirrorUrls,
  };
  if (Object.prototype.hasOwnProperty.call(githubManifest, "releaseUrl")) {
    next.releaseUrl = `${cleanWebBase}/${cleanRepo}/-/releases/tag/${encodeURIComponent(cleanTag)}`;
  }
  return next;
}

async function readResponseTextSafe(res) {
  try {
    return (await res.text()).slice(0, 500);
  } catch {
    return "";
  }
}

export async function createOrGetRelease({
  apiBase = DEFAULT_CNB_API_BASE,
  repo = DEFAULT_CNB_REPO,
  tag,
  targetCommitish = "main",
  releaseName,
  body = "",
  token,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cleanApiBase = String(apiBase || DEFAULT_CNB_API_BASE).replace(/\/+$/, "");
  const cleanRepo = String(repo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanTag = String(tag || "").trim();
  const cleanToken = String(token || "").trim();

  if (!cleanRepo) throw new Error("CNB repo is required");
  if (!cleanTag) throw new Error("Release tag is required");
  if (!cleanToken) throw new Error("CNB_RELEASES_TOKEN is required");

  const createUrl = `${cleanApiBase}/${cleanRepo}/-/releases`;
  const payload = {
    tag_name: cleanTag,
    target_commitish: targetCommitish,
    name: releaseName || `Trime Wanxiang ${cleanTag}`,
    body: body || "",
    draft: false,
    prerelease: false,
    make_latest: "true",
  };

  const createRes = await fetchImpl(createUrl, {
    method: "POST",
    headers: {
      Accept: CNB_ACCEPT_HEADER,
      "Content-Type": "application/json",
      Authorization: `Bearer ${cleanToken}`,
    },
    body: JSON.stringify(payload),
  });

  if (createRes.ok) {
    const data = await createRes.json();
    const id = data?.id ?? data?.release?.id;
    if (id === undefined || id === null || String(id).trim() === "") {
      throw new Error(
        `CNB release create at ${sanitizeUrlForLog(createUrl)} succeeded without release id`,
      );
    }
    return { id: String(id), created: true, release: data };
  }

  if (createRes.status === 409 || createRes.status === 422) {
    const getUrl = `${cleanApiBase}/${cleanRepo}/-/releases/tags/${encodeURIComponent(cleanTag)}`;
    const getRes = await fetchImpl(getUrl, {
      method: "GET",
      headers: {
        Accept: CNB_ACCEPT_HEADER,
        Authorization: `Bearer ${cleanToken}`,
      },
    });
    if (!getRes.ok) {
      const errText = await readResponseTextSafe(getRes);
      throw new Error(
        `CNB existing release lookup failed (${getRes.status}) at ${sanitizeUrlForLog(getUrl)}: ${errText}`,
      );
    }
    const existing = await getRes.json();
    const id = existing?.id ?? existing?.release?.id;
    if (id === undefined || id === null || String(id).trim() === "") {
      throw new Error(
        `CNB existing release lookup at ${sanitizeUrlForLog(getUrl)} returned no release id`,
      );
    }
    return { id: String(id), created: false, release: existing };
  }

  const errText = await readResponseTextSafe(createRes);
  throw new Error(
    `CNB release create failed (${createRes.status}) at ${sanitizeUrlForLog(createUrl)}: ${errText}`,
  );
}

export async function uploadReleaseAsset({
  apiBase = DEFAULT_CNB_API_BASE,
  repo = DEFAULT_CNB_REPO,
  releaseId,
  assetName,
  dataBuffer,
  token,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cleanApiBase = String(apiBase || DEFAULT_CNB_API_BASE).replace(/\/+$/, "");
  const cleanRepo = String(repo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanReleaseId = String(releaseId || "").trim();
  const cleanAssetName = String(assetName || "").trim();
  const cleanToken = String(token || "").trim();

  if (!cleanRepo) throw new Error("CNB repo is required");
  if (!cleanReleaseId) throw new Error("CNB releaseId is required");
  if (!cleanAssetName) throw new Error("assetName is required");
  if (!cleanToken) throw new Error("CNB_RELEASES_TOKEN is required");
  if (!Buffer.isBuffer(dataBuffer) && !(dataBuffer instanceof Uint8Array)) {
    throw new Error("dataBuffer must be a Buffer or Uint8Array");
  }
  const buf = Buffer.isBuffer(dataBuffer) ? dataBuffer : Buffer.from(dataBuffer);

  // Step 2: Request signed upload_url + verify_url
  const uploadMetaUrl = `${cleanApiBase}/${cleanRepo}/-/releases/${encodeURIComponent(cleanReleaseId)}/asset-upload-url`;
  const metaRes = await fetchImpl(uploadMetaUrl, {
    method: "POST",
    headers: {
      Accept: CNB_ACCEPT_HEADER,
      "Content-Type": "application/json",
      Authorization: `Bearer ${cleanToken}`,
    },
    body: JSON.stringify({
      asset_name: cleanAssetName,
      size: buf.byteLength,
      overwrite: true,
      ttl: 0,
    }),
  });
  if (!metaRes.ok) {
    const errText = await readResponseTextSafe(metaRes);
    throw new Error(
      `CNB asset-upload-url failed (${metaRes.status}) for ${cleanAssetName} at ${sanitizeUrlForLog(uploadMetaUrl)}: ${errText}`,
    );
  }
  const metaData = await metaRes.json();
  const uploadUrl = String(metaData?.upload_url || "").trim();
  const verifyUrlRaw = String(metaData?.verify_url || "").trim();
  if (!uploadUrl || !verifyUrlRaw) {
    throw new Error(`CNB asset-upload-url missing upload_url or verify_url for ${cleanAssetName}`);
  }

  // Step 3: PUT asset bytes to signed upload_url WITHOUT Authorization header
  const putRes = await fetchImpl(uploadUrl, {
    method: "PUT",
    headers: {
      "Content-Type": "application/octet-stream",
      "Content-Length": String(buf.byteLength),
    },
    body: buf,
  });
  if (!putRes.ok) {
    const errText = await readResponseTextSafe(putRes);
    throw new Error(
      `CNB asset PUT failed (${putRes.status}) for ${cleanAssetName} at ${sanitizeUrlForLog(uploadUrl)}: ${errText}`,
    );
  }

  // Step 4: Verify upload with Authorization header, ttl=0, and empty body
  const verifyUrl = appendTtlZero(verifyUrlRaw);
  const verifyRes = await fetchImpl(verifyUrl, {
    method: "POST",
    headers: {
      Accept: CNB_ACCEPT_HEADER,
      Authorization: `Bearer ${cleanToken}`,
      "Content-Length": "0",
    },
    body: "",
  });
  if (!verifyRes.ok) {
    const errText = await readResponseTextSafe(verifyRes);
    throw new Error(
      `CNB asset verify failed (${verifyRes.status}) for ${cleanAssetName} at ${sanitizeUrlForLog(verifyUrl)}: ${errText}`,
    );
  }

  return {
    assetName: cleanAssetName,
    size: buf.byteLength,
  };
}

export async function verifyCnbManifest({
  webBase = DEFAULT_CNB_WEB_BASE,
  repo = DEFAULT_CNB_REPO,
  tag,
  manifestName = DEFAULT_MANIFEST_NAME,
  expectedVersionCode,
  expectedSha256,
  expectedApkName,
  fetchImpl = globalThis.fetch,
  retryDelaysMs = DEFAULT_VERIFY_RETRY_DELAYS_MS,
  sleepImpl = defaultSleep,
  logger = console,
} = {}) {
  const cleanWebBase = String(webBase || DEFAULT_CNB_WEB_BASE).trim().replace(/\/+$/, "");
  const cleanRepo = String(repo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanTag = String(tag || "").trim();
  const cleanManifestName = String(manifestName || DEFAULT_MANIFEST_NAME).trim();

  if (!cleanRepo) throw new Error("CNB repo is required for verification");
  if (!cleanTag) throw new Error("Release tag is required for verification");
  if (!cleanManifestName) throw new Error("manifestName is required for verification");

  const manifestUrl = `${cleanWebBase}/${cleanRepo}/-/releases/download/${encodeURIComponent(cleanTag)}/${encodeURIComponent(cleanManifestName)}`;
  const expectedApkPrefix = `${cleanWebBase}/${cleanRepo}/-/releases/download/${encodeURIComponent(cleanTag)}/`;
  const expectedApkSuffix = expectedApkName
    ? `/${encodeURIComponent(String(expectedApkName).trim())}`
    : ".apk";

  const delays = Array.isArray(retryDelaysMs) ? retryDelaysMs : DEFAULT_VERIFY_RETRY_DELAYS_MS;
  const maxAttempts = delays.length + 1;
  let lastError = null;

  for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
    try {
      const res = await fetchImpl(manifestUrl, {
        method: "GET",
        headers: {
          Accept: "application/json",
        },
      });
      if (res.status !== 200) {
        const errText = await readResponseTextSafe(res);
        throw new Error(
          `HTTP ${res.status} at ${sanitizeUrlForLog(manifestUrl)}${errText ? `: ${errText}` : ""}`,
        );
      }

      const rawText = await res.text();
      let parsed;
      try {
        parsed = JSON.parse(rawText);
      } catch (err) {
        throw new Error(`Invalid JSON at ${sanitizeUrlForLog(manifestUrl)}: ${err.message}`);
      }

      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        throw new Error(`Manifest at ${sanitizeUrlForLog(manifestUrl)} is not a JSON object`);
      }

      if (
        expectedVersionCode !== undefined &&
        expectedVersionCode !== null &&
        Number(parsed.versionCode) !== Number(expectedVersionCode)
      ) {
        throw new Error(
          `versionCode mismatch: expected ${expectedVersionCode}, got ${parsed.versionCode}`,
        );
      }

      if (expectedSha256) {
        const actualSha = String(parsed.sha256 || "").trim().toLowerCase();
        const wantSha = String(expectedSha256).trim().toLowerCase();
        if (actualSha !== wantSha) {
          throw new Error(`sha256 mismatch: expected ${wantSha}, got ${actualSha || "<empty>"}`);
        }
      }

      const actualApkUrl = String(parsed.apkUrl || "").trim();
      if (!actualApkUrl.startsWith(expectedApkPrefix) || !actualApkUrl.endsWith(expectedApkSuffix)) {
        throw new Error(
          `apkUrl mismatch: expected prefix "${expectedApkPrefix}" and suffix "${expectedApkSuffix}", got "${sanitizeUrlForLog(actualApkUrl)}"`,
        );
      }

      logger?.log?.(
        `[cnb-sync] Verified ${cleanManifestName} on attempt ${attempt}/${maxAttempts} (versionCode=${parsed.versionCode})`,
      );
      return {
        url: manifestUrl,
        manifest: parsed,
        attempts: attempt,
      };
    } catch (err) {
      lastError = err;
      if (attempt < maxAttempts) {
        const delayMs = delays[attempt - 1] ?? 2000;
        logger?.log?.(
          `[cnb-sync] Verify attempt ${attempt}/${maxAttempts} failed (${err.message}); retrying in ${delayMs}ms...`,
        );
        await sleepImpl(delayMs);
      }
    }
  }

  throw new Error(
    `CNB manifest verification failed after ${maxAttempts} attempts at ${sanitizeUrlForLog(manifestUrl)}: ${lastError?.message || lastError}`,
  );
}

export async function syncCnbRelease({
  repo = process.env.CNB_REPO || DEFAULT_CNB_REPO,
  tag,
  apkPath,
  updateJsonPath,
  manifestName = DEFAULT_MANIFEST_NAME,
  releaseName,
  body = "",
  targetCommitish = "main",
  token = "",
  tokenFile = "",
  apiBase = DEFAULT_CNB_API_BASE,
  webBase = DEFAULT_CNB_WEB_BASE,
  skipVerify = false,
  verifyRetryDelaysMs = DEFAULT_VERIFY_RETRY_DELAYS_MS,
  sleepImpl = defaultSleep,
  fetchImpl = globalThis.fetch,
  logger = console,
} = {}) {
  const cleanTag = String(tag || "").trim();
  const cleanManifestName = String(manifestName || DEFAULT_MANIFEST_NAME).trim();
  const cleanToken = resolveCnbToken({ token, tokenFile });
  if (!cleanTag) throw new Error("--tag is required");
  if (!apkPath) throw new Error("--apk is required");
  if (!updateJsonPath) throw new Error("--update-json is required");
  if (!cleanManifestName) throw new Error("--manifest-name must not be empty");
  if (!cleanToken) {
    throw new Error("CNB_RELEASES_TOKEN is required (via --token-file, --token, or env)");
  }

  const apkBuffer = fs.readFileSync(apkPath);
  if (apkBuffer.byteLength === 0) {
    throw new Error(`APK file is empty: ${apkPath}`);
  }
  const apkFilename = path.basename(apkPath);
  const githubManifest = JSON.parse(fs.readFileSync(updateJsonPath, "utf8"));
  const cnbManifest = buildCnbUpdateManifest(githubManifest, {
    repo,
    tag: cleanTag,
    apkFilename,
    webBase,
  });
  const cnbManifestBuffer = Buffer.from(`${JSON.stringify(cnbManifest, null, 2)}\n`, "utf8");

  const effectiveReleaseName = releaseName || `Trime Wanxiang ${cleanTag}`;
  const { id: releaseId, created } = await createOrGetRelease({
    apiBase,
    repo,
    tag: cleanTag,
    targetCommitish,
    releaseName: effectiveReleaseName,
    body,
    token: cleanToken,
    fetchImpl,
  });
  logger?.log?.(
    `[cnb-sync] ${created ? "Created" : "Reusing existing"} release ${cleanTag} (id=${releaseId}) on ${repo}`,
  );

  // Strictly upload & verify APK before manifest so clients never see a manifest pointing to a missing APK.
  await uploadReleaseAsset({
    apiBase,
    repo,
    releaseId,
    assetName: apkFilename,
    dataBuffer: apkBuffer,
    token: cleanToken,
    fetchImpl,
  });
  logger?.log?.(`[cnb-sync] Uploaded ${apkFilename} (${apkBuffer.byteLength} bytes)`);

  await uploadReleaseAsset({
    apiBase,
    repo,
    releaseId,
    assetName: cleanManifestName,
    dataBuffer: cnbManifestBuffer,
    token: cleanToken,
    fetchImpl,
  });
  logger?.log?.(
    `[cnb-sync] Uploaded ${cleanManifestName} (${cnbManifestBuffer.byteLength} bytes)`,
  );

  let verification = null;
  if (!skipVerify) {
    verification = await verifyCnbManifest({
      webBase,
      repo,
      tag: cleanTag,
      manifestName: cleanManifestName,
      expectedVersionCode: cnbManifest.versionCode,
      expectedSha256: cnbManifest.sha256,
      expectedApkName: apkFilename,
      fetchImpl,
      retryDelaysMs: verifyRetryDelaysMs,
      sleepImpl,
      logger,
    });
  }

  return {
    releaseId,
    created,
    repo,
    tag: cleanTag,
    apkFilename,
    manifestName: cleanManifestName,
    cnbManifest,
    verified: !skipVerify,
    verification,
  };
}

export function parseArgs(argv = process.argv.slice(2)) {
  const opts = {
    repo: process.env.CNB_REPO || DEFAULT_CNB_REPO,
    tag: process.env.RELEASE_TAG || "",
    apkPath: "",
    updateJsonPath: "",
    manifestName: DEFAULT_MANIFEST_NAME,
    releaseName: "",
    body: "",
    targetCommitish: "main",
    token: "",
    tokenFile: "",
    apiBase: process.env.CNB_API_BASE || DEFAULT_CNB_API_BASE,
    webBase: process.env.CNB_WEB_BASE || DEFAULT_CNB_WEB_BASE,
    skipVerify: false,
  };

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    const next = () => {
      if (i + 1 >= argv.length) {
        throw new Error(`Missing value for ${arg}`);
      }
      i += 1;
      return argv[i];
    };
    switch (arg) {
      case "--repo":
        opts.repo = next();
        break;
      case "--tag":
        opts.tag = next();
        break;
      case "--apk":
        opts.apkPath = next();
        break;
      case "--update-json":
        opts.updateJsonPath = next();
        break;
      case "--manifest-name":
        opts.manifestName = next();
        break;
      case "--release-name":
        opts.releaseName = next();
        break;
      case "--body":
        opts.body = next();
        break;
      case "--body-file":
        opts.body = fs.readFileSync(next(), "utf8");
        break;
      case "--target-commitish":
        opts.targetCommitish = next();
        break;
      case "--token":
        opts.token = next();
        break;
      case "--token-file":
        opts.tokenFile = next();
        break;
      case "--api-base":
        opts.apiBase = next();
        break;
      case "--web-base":
        opts.webBase = next();
        break;
      case "--skip-verify":
        opts.skipVerify = true;
        break;
      default:
        throw new Error(`Unknown option: ${arg}`);
    }
  }
  return opts;
}

const isMainModule =
  process.argv[1] &&
  import.meta.url === pathToFileURL(fs.realpathSync(process.argv[1])).href;

if (isMainModule) {
  (async () => {
    const opts = parseArgs(process.argv.slice(2));
    const result = await syncCnbRelease(opts);
    console.log(
      `[cnb-sync] Published ${result.tag} to ${opts.webBase.replace(/\/+$/, "")}/${result.repo}/-/releases/tag/${result.tag}`,
    );
  })().catch((err) => {
    console.error(`[cnb-sync] ERROR: ${err?.message || err}`);
    process.exit(1);
  });
}
