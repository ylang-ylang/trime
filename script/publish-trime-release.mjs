#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 ylang-ylang
// SPDX-License-Identifier: GPL-3.0-or-later
//
// One-stop dual-site release publisher for Trime Wanxiang:
// 1. Verify signed APK with apksigner (if available on host, fail-fast on bad signature)
// 2. Compute APK size & lowercase 64-hex SHA-256
// 3. Sync CNB Release FIRST (APK -> CNB manifest) so CNB APK URL is live immediately
// 4. Generate GitHub update-manifest.json with CNB APK URL first in mirrorUrls
// 5. Publish GitHub Release idempotently via gh CLI (APK -> update-manifest.json)
// 6. Verify both CNB & GitHub update-manifest.json return HTTP 200 with matching versionCode & sha256

import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { pathToFileURL } from "node:url";

import {
  DEFAULT_CNB_API_BASE,
  DEFAULT_CNB_REPO,
  DEFAULT_CNB_WEB_BASE,
  DEFAULT_MANIFEST_NAME,
  DEFAULT_VERIFY_RETRY_DELAYS_MS,
  resolveCnbToken,
  sanitizeUrlForLog,
  syncCnbRelease,
  verifyCnbManifest,
} from "./sync-cnb-release.mjs";

export const DEFAULT_GITHUB_REPO = "ylang-ylang/trime";
export const DEFAULT_GITHUB_WEB_BASE = "https://github.com";

const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/;
const defaultSleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export function computeFileSha256AndSize(filePath) {
  const buf = fs.readFileSync(filePath);
  if (buf.byteLength === 0) {
    throw new Error(`APK file is empty: ${filePath}`);
  }
  const sha256 = crypto.createHash("sha256").update(buf).digest("hex").toLowerCase();
  return {
    size: buf.byteLength,
    sha256,
  };
}

export function buildGithubUpdateManifest({
  versionCode,
  versionName,
  apkName,
  tag,
  githubRepo = DEFAULT_GITHUB_REPO,
  cnbRepo = DEFAULT_CNB_REPO,
  githubWebBase = DEFAULT_GITHUB_WEB_BASE,
  cnbWebBase = DEFAULT_CNB_WEB_BASE,
  includeCnbMirror = true,
  sha256,
  size,
  notes = "",
  extraMirrorUrls = [],
} = {}) {
  const parsedVersionCode = Number(versionCode);
  if (!Number.isInteger(parsedVersionCode) || parsedVersionCode <= 0) {
    throw new Error(`Invalid versionCode: ${versionCode}`);
  }
  const cleanVersionName = String(versionName || "").trim();
  const cleanApkName = String(apkName || "").trim();
  const cleanTag = String(tag || "").trim();
  const cleanGithubRepo = String(githubRepo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanCnbRepo = String(cnbRepo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanGithubWebBase = String(githubWebBase || DEFAULT_GITHUB_WEB_BASE)
    .trim()
    .replace(/\/+$/, "");
  const cleanCnbWebBase = String(cnbWebBase || DEFAULT_CNB_WEB_BASE).trim().replace(/\/+$/, "");
  const cleanSha256 = String(sha256 || "").trim().toLowerCase();
  const parsedSize = Number(size);

  if (!cleanVersionName) throw new Error("versionName is required");
  if (!cleanApkName) throw new Error("apkName is required");
  if (!cleanTag) throw new Error("tag is required");
  if (!cleanGithubRepo) throw new Error("githubRepo is required");
  if (!SHA256_HEX_REGEX.test(cleanSha256)) {
    throw new Error(`Invalid sha256 (must be 64 lowercase hex chars): ${sha256}`);
  }
  if (!Number.isInteger(parsedSize) || parsedSize <= 0) {
    throw new Error(`Invalid APK size: ${size}`);
  }

  const githubApkUrl = `${cleanGithubWebBase}/${cleanGithubRepo}/releases/download/${encodeURIComponent(cleanTag)}/${encodeURIComponent(cleanApkName)}`;
  const mirrorUrls = [];

  if (includeCnbMirror && cleanCnbRepo) {
    const cnbApkUrl = `${cleanCnbWebBase}/${cleanCnbRepo}/-/releases/download/${encodeURIComponent(cleanTag)}/${encodeURIComponent(cleanApkName)}`;
    if (cnbApkUrl !== githubApkUrl) {
      mirrorUrls.push(cnbApkUrl);
    }
  }

  for (const extra of Array.isArray(extraMirrorUrls) ? extraMirrorUrls : []) {
    const clean = String(extra || "").trim();
    if (!clean || clean === githubApkUrl) continue;
    if (!mirrorUrls.includes(clean)) {
      mirrorUrls.push(clean);
    }
  }

  return {
    versionCode: parsedVersionCode,
    versionName: cleanVersionName,
    apkName: cleanApkName,
    apkUrl: githubApkUrl,
    mirrorUrls,
    sha256: cleanSha256,
    size: parsedSize,
    notes: String(notes || "").trim(),
  };
}

export function verifyApkSignatureIfAvailable(
  apkPath,
  { apksignerBin = "apksigner", execFileSyncImpl = execFileSync, logger = console } = {},
) {
  try {
    execFileSyncImpl(apksignerBin, ["verify", "--print-certs", apkPath], {
      stdio: ["ignore", "pipe", "pipe"],
      encoding: "utf8",
    });
    logger?.log?.(`[publish] apksigner verification passed for ${path.basename(apkPath)}`);
    return { checked: true };
  } catch (err) {
    if (err?.code === "ENOENT") {
      logger?.log?.(
        `[publish] ${apksignerBin} not found on PATH; skipping local APK signature check`,
      );
      return { checked: false };
    }
    const detail = String(err?.stderr || err?.stdout || err?.message || err).trim().slice(0, 500);
    throw new Error(`APK signature verification failed for ${apkPath}: ${detail}`);
  }
}

export async function verifyGithubManifest({
  webBase = DEFAULT_GITHUB_WEB_BASE,
  repo = DEFAULT_GITHUB_REPO,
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
  const cleanWebBase = String(webBase || DEFAULT_GITHUB_WEB_BASE).trim().replace(/\/+$/, "");
  const cleanRepo = String(repo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanTag = String(tag || "").trim();
  const cleanManifestName = String(manifestName || DEFAULT_MANIFEST_NAME).trim();

  const manifestUrl = `${cleanWebBase}/${cleanRepo}/releases/download/${encodeURIComponent(cleanTag)}/${encodeURIComponent(cleanManifestName)}`;
  const expectedApkPrefix = `${cleanWebBase}/${cleanRepo}/releases/download/${encodeURIComponent(cleanTag)}/`;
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
        throw new Error(`HTTP ${res.status} at ${sanitizeUrlForLog(manifestUrl)}`);
      }
      const parsed = JSON.parse(await res.text());
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        throw new Error(`Manifest at ${sanitizeUrlForLog(manifestUrl)} is not a JSON object`);
      }
      if (Number(parsed.versionCode) !== Number(expectedVersionCode)) {
        throw new Error(
          `versionCode mismatch: expected ${expectedVersionCode}, got ${parsed.versionCode}`,
        );
      }
      const actualSha = String(parsed.sha256 || "").trim().toLowerCase();
      const wantSha = String(expectedSha256 || "").trim().toLowerCase();
      if (actualSha !== wantSha) {
        throw new Error(`sha256 mismatch: expected ${wantSha}, got ${actualSha || "<empty>"}`);
      }
      const actualApkUrl = String(parsed.apkUrl || "").trim();
      if (!actualApkUrl.startsWith(expectedApkPrefix) || !actualApkUrl.endsWith(expectedApkSuffix)) {
        throw new Error(
          `apkUrl mismatch: expected prefix "${expectedApkPrefix}" and suffix "${expectedApkSuffix}", got "${sanitizeUrlForLog(actualApkUrl)}"`,
        );
      }
      logger?.log?.(
        `[publish] Verified GitHub ${cleanManifestName} on attempt ${attempt}/${maxAttempts} (versionCode=${parsed.versionCode})`,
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
          `[publish] GitHub verify attempt ${attempt}/${maxAttempts} failed (${err.message}); retrying in ${delayMs}ms...`,
        );
        await sleepImpl(delayMs);
      }
    }
  }

  throw new Error(
    `GitHub manifest verification failed after ${maxAttempts} attempts at ${sanitizeUrlForLog(manifestUrl)}: ${lastError?.message || lastError}`,
  );
}

export function publishGithubRelease({
  githubRepo = DEFAULT_GITHUB_REPO,
  tag,
  targetCommitish = "",
  releaseName,
  notes = "",
  apkPath,
  manifestPath,
  manifestName = DEFAULT_MANIFEST_NAME,
  ghBin = "gh",
  execFileSyncImpl = execFileSync,
  logger = console,
} = {}) {
  const cleanRepo = String(githubRepo || "").trim().replace(/^\/+|\/+$/g, "");
  const cleanTag = String(tag || "").trim();
  const cleanTarget = String(targetCommitish || "").trim();
  const effectiveTitle = releaseName || cleanTag;

  let releaseExists = false;
  try {
    execFileSyncImpl(ghBin, ["release", "view", cleanTag, "--repo", cleanRepo], {
      stdio: ["ignore", "pipe", "pipe"],
      encoding: "utf8",
    });
    releaseExists = true;
  } catch {
    releaseExists = false;
  }

  // Strictly upload APK first so update-manifest.json never references a missing APK.
  if (releaseExists) {
    logger?.log?.(`[publish] Updating existing GitHub release ${cleanTag} on ${cleanRepo}`);
    try {
      const releaseJson = execFileSyncImpl(
        ghBin,
        ["api", `repos/${cleanRepo}/releases/tags/${encodeURIComponent(cleanTag)}`],
        { stdio: ["ignore", "pipe", "pipe"], encoding: "utf8" },
      );
      const parsed = releaseJson ? JSON.parse(releaseJson) : null;
      if (parsed?.id) {
        execFileSyncImpl(
          ghBin,
          [
            "api",
            "--method",
            "PATCH",
            `repos/${cleanRepo}/releases/${parsed.id}`,
            "-f",
            `name=${effectiveTitle}`,
            "-f",
            `body=${notes || ""}`,
            "-f",
            "make_latest=true",
          ],
          { stdio: ["ignore", "pipe", "pipe"], encoding: "utf8" },
        );
      }
    } catch (err) {
      logger?.log?.(
        `[publish] Warning: could not update GitHub release metadata (${err?.message || err}); continuing asset upload`,
      );
    }
    execFileSyncImpl(
      ghBin,
      ["release", "upload", cleanTag, apkPath, "--repo", cleanRepo, "--clobber"],
      { stdio: ["ignore", "pipe", "pipe"], encoding: "utf8" },
    );
  } else {
    logger?.log?.(`[publish] Creating GitHub release ${cleanTag} on ${cleanRepo}`);
    const createArgs = [
      "release",
      "create",
      cleanTag,
      apkPath,
      "--repo",
      cleanRepo,
      "--title",
      effectiveTitle,
      "--notes",
      notes || "",
    ];
    if (cleanTarget) {
      createArgs.push("--target", cleanTarget);
    }
    execFileSyncImpl(ghBin, createArgs, { stdio: ["ignore", "pipe", "pipe"], encoding: "utf8" });
  }

  // Ensure the uploaded manifest asset filename matches manifestName exactly.
  let uploadManifestPath = manifestPath;
  let stagingDir = null;
  try {
    if (path.basename(manifestPath) !== manifestName) {
      stagingDir = fs.mkdtempSync(path.join(os.tmpdir(), "trime-gh-manifest-"));
      uploadManifestPath = path.join(stagingDir, manifestName);
      fs.copyFileSync(manifestPath, uploadManifestPath);
    }
    execFileSyncImpl(
      ghBin,
      ["release", "upload", cleanTag, uploadManifestPath, "--repo", cleanRepo, "--clobber"],
      { stdio: ["ignore", "pipe", "pipe"], encoding: "utf8" },
    );
    logger?.log?.(`[publish] Uploaded ${manifestName} to GitHub release ${cleanTag}`);
  } finally {
    if (stagingDir) {
      fs.rmSync(stagingDir, { recursive: true, force: true });
    }
  }

  return {
    repo: cleanRepo,
    tag: cleanTag,
    created: !releaseExists,
  };
}

export async function publishTrimeRelease({
  tag,
  targetCommitish = "",
  apkPath,
  versionCode,
  versionName,
  notes = "",
  releaseName = "",
  githubRepo = DEFAULT_GITHUB_REPO,
  cnbRepo = DEFAULT_CNB_REPO,
  githubWebBase = DEFAULT_GITHUB_WEB_BASE,
  cnbApiBase = DEFAULT_CNB_API_BASE,
  cnbWebBase = DEFAULT_CNB_WEB_BASE,
  cnbToken = "",
  cnbTokenFile = "",
  manifestName = DEFAULT_MANIFEST_NAME,
  outManifestPath = "",
  skipCnb = false,
  skipGithub = false,
  skipVerify = false,
  apksignerBin = "apksigner",
  ghBin = "gh",
  verifyRetryDelaysMs = DEFAULT_VERIFY_RETRY_DELAYS_MS,
  sleepImpl = defaultSleep,
  fetchImpl = globalThis.fetch,
  execFileSyncImpl = execFileSync,
  logger = console,
} = {}) {
  const cleanTag = String(tag || "").trim();
  if (!cleanTag) throw new Error("--tag is required");
  if (!apkPath) throw new Error("--apk is required");
  if (!fs.existsSync(apkPath)) throw new Error(`APK file not found: ${apkPath}`);

  verifyApkSignatureIfAvailable(apkPath, { apksignerBin, execFileSyncImpl, logger });
  const { size, sha256 } = computeFileSha256AndSize(apkPath);
  const apkName = path.basename(apkPath);

  const githubManifest = buildGithubUpdateManifest({
    versionCode,
    versionName,
    apkName,
    tag: cleanTag,
    githubRepo,
    cnbRepo,
    githubWebBase,
    cnbWebBase,
    includeCnbMirror: !skipCnb,
    sha256,
    size,
    notes,
  });

  let tempDir = null;
  let manifestFilePath = String(outManifestPath || "").trim();
  try {
    if (manifestFilePath) {
      fs.mkdirSync(path.dirname(path.resolve(manifestFilePath)), { recursive: true });
    } else {
      tempDir = fs.mkdtempSync(path.join(os.tmpdir(), "trime-publish-"));
      manifestFilePath = path.join(tempDir, manifestName);
    }
    fs.writeFileSync(manifestFilePath, `${JSON.stringify(githubManifest, null, 2)}\n`, "utf8");
    logger?.log?.(
      `[publish] Generated GitHub ${manifestName} (versionCode=${githubManifest.versionCode}, sha256=${sha256}, size=${size})`,
    );

    const effectiveReleaseName = releaseName || `Trime Wanxiang ${cleanTag}`;
    let cnbResult = null;
    if (!skipCnb) {
      const resolvedCnbToken = resolveCnbToken({ token: cnbToken, tokenFile: cnbTokenFile });
      cnbResult = await syncCnbRelease({
        repo: cnbRepo,
        tag: cleanTag,
        apkPath,
        updateJsonPath: manifestFilePath,
        manifestName,
        releaseName: effectiveReleaseName,
        body: notes,
        token: resolvedCnbToken,
        apiBase: cnbApiBase,
        webBase: cnbWebBase,
        skipVerify,
        verifyRetryDelaysMs,
        sleepImpl,
        fetchImpl,
        logger,
      });
    }

    let githubResult = null;
    if (!skipGithub) {
      githubResult = publishGithubRelease({
        githubRepo,
        tag: cleanTag,
        targetCommitish,
        releaseName: effectiveReleaseName,
        notes,
        apkPath,
        manifestPath: manifestFilePath,
        manifestName,
        ghBin,
        execFileSyncImpl,
        logger,
      });
    }

    let githubVerification = null;
    let cnbVerification = cnbResult?.verification || null;
    if (!skipVerify) {
      if (!skipGithub) {
        githubVerification = await verifyGithubManifest({
          webBase: githubWebBase,
          repo: githubRepo,
          tag: cleanTag,
          manifestName,
          expectedVersionCode: githubManifest.versionCode,
          expectedSha256: sha256,
          expectedApkName: apkName,
          fetchImpl,
          retryDelaysMs: verifyRetryDelaysMs,
          sleepImpl,
          logger,
        });
      }
      if (!skipCnb && !cnbVerification) {
        cnbVerification = await verifyCnbManifest({
          webBase: cnbWebBase,
          repo: cnbRepo,
          tag: cleanTag,
          manifestName,
          expectedVersionCode: githubManifest.versionCode,
          expectedSha256: sha256,
          expectedApkName: apkName,
          fetchImpl,
          retryDelaysMs: verifyRetryDelaysMs,
          sleepImpl,
          logger,
        });
      }
      if (githubVerification && cnbVerification) {
        if (
          Number(githubVerification.manifest.versionCode) !==
            Number(cnbVerification.manifest.versionCode) ||
          String(githubVerification.manifest.sha256).toLowerCase() !==
            String(cnbVerification.manifest.sha256).toLowerCase()
        ) {
          throw new Error(
            "Cross-site manifest mismatch between GitHub and CNB (versionCode or sha256 differs)",
          );
        }
        logger?.log?.(
          `[publish] Dual-site verification passed (GitHub & CNB consistent: versionCode=${githubManifest.versionCode}, sha256=${sha256})`,
        );
      }
    }

    return {
      tag: cleanTag,
      apkName,
      size,
      sha256,
      githubManifest,
      cnbResult,
      githubResult,
      cnbVerification,
      githubVerification,
    };
  } finally {
    if (tempDir) {
      fs.rmSync(tempDir, { recursive: true, force: true });
    }
  }
}

export function parseArgs(argv = process.argv.slice(2)) {
  const opts = {
    tag: "",
    targetCommitish: "",
    apkPath: "",
    versionCode: 0,
    versionName: "",
    notes: "",
    releaseName: "",
    githubRepo: process.env.GITHUB_REPO || DEFAULT_GITHUB_REPO,
    cnbRepo: process.env.CNB_REPO || DEFAULT_CNB_REPO,
    githubWebBase: process.env.GITHUB_WEB_BASE || DEFAULT_GITHUB_WEB_BASE,
    cnbApiBase: process.env.CNB_API_BASE || DEFAULT_CNB_API_BASE,
    cnbWebBase: process.env.CNB_WEB_BASE || DEFAULT_CNB_WEB_BASE,
    cnbToken: "",
    cnbTokenFile: "",
    manifestName: DEFAULT_MANIFEST_NAME,
    outManifestPath: "",
    apksignerBin: "apksigner",
    skipCnb: false,
    skipGithub: false,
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
      case "--tag":
        opts.tag = next();
        break;
      case "--target":
      case "--target-commitish":
        opts.targetCommitish = next();
        break;
      case "--apk":
        opts.apkPath = next();
        break;
      case "--version-code":
        opts.versionCode = Number(next());
        break;
      case "--version-name":
        opts.versionName = next();
        break;
      case "--notes":
        opts.notes = next();
        break;
      case "--notes-file":
        opts.notes = fs.readFileSync(next(), "utf8");
        break;
      case "--release-name":
        opts.releaseName = next();
        break;
      case "--github-repo":
        opts.githubRepo = next();
        break;
      case "--cnb-repo":
        opts.cnbRepo = next();
        break;
      case "--github-web-base":
        opts.githubWebBase = next();
        break;
      case "--cnb-api-base":
        opts.cnbApiBase = next();
        break;
      case "--cnb-web-base":
        opts.cnbWebBase = next();
        break;
      case "--cnb-token":
        opts.cnbToken = next();
        break;
      case "--cnb-token-file":
      case "--token-file":
        opts.cnbTokenFile = next();
        break;
      case "--manifest-name":
        opts.manifestName = next();
        break;
      case "--out-manifest":
        opts.outManifestPath = next();
        break;
      case "--apksigner":
        opts.apksignerBin = next();
        break;
      case "--skip-cnb":
        opts.skipCnb = true;
        break;
      case "--skip-github":
        opts.skipGithub = true;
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
    const result = await publishTrimeRelease(opts);
    console.log(
      `[publish] Done ${result.tag} (apk=${result.apkName}, size=${result.size}, sha256=${result.sha256})`,
    );
  })().catch((err) => {
    console.error(`[publish] ERROR: ${err?.message || err}`);
    process.exit(1);
  });
}
