// SPDX-FileCopyrightText: 2026 ylang-ylang
// SPDX-License-Identifier: GPL-3.0-or-later

import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { execFile } from "node:child_process";
import { promisify } from "node:util";

import {
  CNB_ACCEPT_HEADER,
  DEFAULT_CNB_REPO,
  DEFAULT_MANIFEST_NAME,
  appendTtlZero,
  buildCnbUpdateManifest,
  resolveCnbToken,
  sanitizeUrlForLog,
  syncCnbRelease,
  verifyCnbManifest,
} from "../sync-cnb-release.mjs";

import {
  DEFAULT_GITHUB_REPO,
  buildGithubUpdateManifest,
  publishTrimeRelease,
  verifyApkSignatureIfAvailable,
} from "../publish-trime-release.mjs";

const execFileAsync = promisify(execFile);

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

async function startMockCnbServer(options = {}) {
  const {
    repo = DEFAULT_CNB_REPO,
    existingStatus = null,
    verifyHasQuery = false,
    failPutStatus = null,
    releaseId = "rel-trime-11",
    downloadManifestFailCount = 0,
  } = options;

  const calls = [];
  const uploadedAssets = new Map();
  let origin = "";
  let downloadManifestAttempts = 0;

  const server = http.createServer(async (req, res) => {
    const bodyBuf = await readBody(req);
    const parsedUrl = new URL(req.url, origin);
    calls.push({
      method: req.method,
      pathname: parsedUrl.pathname,
      search: parsedUrl.search,
      headers: { ...req.headers },
      bodyText: bodyBuf.toString("utf8"),
      bodyBytes: bodyBuf,
    });

    // Step 1: Create release
    if (req.method === "POST" && parsedUrl.pathname === `/${repo}/-/releases`) {
      if (existingStatus) {
        res.writeHead(existingStatus, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ message: "release already exists" }));
        return;
      }
      res.writeHead(201, { "Content-Type": "application/json" });
      res.end(
        JSON.stringify({ id: releaseId, tag_name: JSON.parse(bodyBuf.toString("utf8")).tag_name }),
      );
      return;
    }

    // Step 1b: Existing release lookup
    if (req.method === "GET" && parsedUrl.pathname.startsWith(`/${repo}/-/releases/tags/`)) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ id: releaseId }));
      return;
    }

    // Step 2: Request asset-upload-url
    if (
      req.method === "POST" &&
      parsedUrl.pathname === `/${repo}/-/releases/${releaseId}/asset-upload-url`
    ) {
      const payload = JSON.parse(bodyBuf.toString("utf8"));
      const encodedName = encodeURIComponent(payload.asset_name);
      const uploadUrl = `${origin}/cos-signed/${encodedName}?X-Cos-Security-Token=TOP_SECRET_COS_TOKEN`;
      const verifyUrl = verifyHasQuery
        ? `${origin}/verify/${encodedName}?sig=VERIFY_SECRET_SIG`
        : `${origin}/verify/${encodedName}`;
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ upload_url: uploadUrl, verify_url: verifyUrl }));
      return;
    }

    // Step 3: PUT signed upload_url
    if (req.method === "PUT" && parsedUrl.pathname.startsWith("/cos-signed/")) {
      if (failPutStatus) {
        res.writeHead(failPutStatus, { "Content-Type": "text/plain" });
        res.end("AccessDenied");
        return;
      }
      const assetName = decodeURIComponent(parsedUrl.pathname.slice("/cos-signed/".length));
      uploadedAssets.set(assetName, bodyBuf);
      res.writeHead(200);
      res.end();
      return;
    }

    // Step 4: POST verify_url
    if (req.method === "POST" && parsedUrl.pathname.startsWith("/verify/")) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true }));
      return;
    }

    // Download endpoint for post-publish manifest verification
    const downloadPrefix = `/${repo}/-/releases/download/`;
    if (req.method === "GET" && parsedUrl.pathname.startsWith(downloadPrefix)) {
      downloadManifestAttempts += 1;
      if (downloadManifestAttempts <= downloadManifestFailCount) {
        res.writeHead(404, { "Content-Type": "text/plain" });
        res.end("Not yet propagated");
        return;
      }
      const parts = parsedUrl.pathname.slice(downloadPrefix.length).split("/");
      const assetName = decodeURIComponent(parts.slice(1).join("/"));
      const content = uploadedAssets.get(assetName);
      if (!content) {
        res.writeHead(404, { "Content-Type": "text/plain" });
        res.end("Missing asset");
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(content);
      return;
    }

    res.writeHead(404, { "Content-Type": "text/plain" });
    res.end(`Unexpected ${req.method} ${req.url}`);
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const addr = server.address();
  origin = `http://127.0.0.1:${addr.port}`;

  return {
    origin,
    calls,
    uploadedAssets,
    getDownloadManifestAttempts: () => downloadManifestAttempts,
    async close() {
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

function makeTempReleaseFiles() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "trime-cnb-sync-test-"));
  const apkBytes = Buffer.from("fake-signed-trime-apk-binary-ylang-11");
  const sha256 = crypto.createHash("sha256").update(apkBytes).digest("hex");
  const apkName = "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk";
  const apkPath = path.join(dir, apkName);
  const updateJsonPath = path.join(dir, DEFAULT_MANIFEST_NAME);

  fs.writeFileSync(apkPath, apkBytes);
  const githubManifest = {
    versionCode: 20261112,
    versionName: "3.3.13-ylang.11",
    apkName,
    apkUrl: `https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.11/${apkName}`,
    mirrorUrls: [
      `https://cnb.cool/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${apkName}`,
    ],
    sha256,
    size: apkBytes.byteLength,
    notes: "Dual-source concurrent updater with CNB mirror",
  };
  fs.writeFileSync(updateJsonPath, `${JSON.stringify(githubManifest, null, 2)}\n`, "utf8");

  return {
    dir,
    apkPath,
    apkName,
    apkBytes,
    sha256,
    updateJsonPath,
    githubManifest,
    cleanup() {
      fs.rmSync(dir, { recursive: true, force: true });
    },
  };
}

test("buildCnbUpdateManifest rewrites apkUrl, preserves all fields, and keeps GitHub apkUrl in mirrorUrls deduplicated", () => {
  const sha = "a".repeat(64);
  const apkName = "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk";
  const ghApkUrl = `https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.11/${apkName}`;
  const cnbApkUrl = `https://cnb.cool/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${apkName}`;
  const extraMirror = "https://mirror.example.com/trime.apk";

  const gh = {
    versionCode: 20261112,
    versionName: "3.3.13-ylang.11",
    apkName,
    apkUrl: ghApkUrl,
    mirrorUrls: [cnbApkUrl, extraMirror, ghApkUrl],
    sha256: sha,
    size: 34800000,
    notes: "Dual-site mirror",
  };

  const cnb = buildCnbUpdateManifest(gh, {
    repo: DEFAULT_CNB_REPO,
    tag: "v3.3.13-ylang.11",
    apkFilename: apkName,
  });

  assert.equal(cnb.apkUrl, cnbApkUrl);
  assert.deepEqual(cnb.mirrorUrls, [ghApkUrl, extraMirror]);
  assert.equal(cnb.versionCode, 20261112);
  assert.equal(cnb.versionName, "3.3.13-ylang.11");
  assert.equal(cnb.apkName, apkName);
  assert.equal(cnb.sha256, sha);
  assert.equal(cnb.size, 34800000);
  assert.equal(cnb.notes, "Dual-site mirror");
  assert.equal(Object.prototype.hasOwnProperty.call(cnb, "releaseUrl"), false);
});

test("buildGithubUpdateManifest puts CNB APK URL first in mirrorUrls and deduplicates", () => {
  const sha = "b".repeat(64);
  const apkName = "com.osfans.trime.ylang-3.3.13-ylang.11-arm64-v8a-release-signed.apk";

  const manifest = buildGithubUpdateManifest({
    versionCode: 20261112,
    versionName: "3.3.13-ylang.11",
    apkName,
    tag: "v3.3.13-ylang.11",
    githubRepo: DEFAULT_GITHUB_REPO,
    cnbRepo: DEFAULT_CNB_REPO,
    sha256: sha.toUpperCase(),
    size: 35000000,
    notes: "Release notes",
    extraMirrorUrls: [
      `https://cnb.cool/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${apkName}`,
      "https://backup.example.com/trime.apk",
    ],
  });

  assert.equal(manifest.versionCode, 20261112);
  assert.equal(manifest.versionName, "3.3.13-ylang.11");
  assert.equal(manifest.apkName, apkName);
  assert.equal(manifest.sha256, sha);
  assert.equal(manifest.size, 35000000);
  assert.equal(
    manifest.apkUrl,
    `https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.11/${apkName}`,
  );
  assert.deepEqual(manifest.mirrorUrls, [
    `https://cnb.cool/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${apkName}`,
    "https://backup.example.com/trime.apk",
  ]);

  const noCnb = buildGithubUpdateManifest({
    versionCode: 20261112,
    versionName: "3.3.13-ylang.11",
    apkName,
    tag: "v3.3.13-ylang.11",
    includeCnbMirror: false,
    sha256: sha,
    size: 35000000,
  });
  assert.deepEqual(noCnb.mirrorUrls, []);
});

test("appendTtlZero, sanitizeUrlForLog, and resolveCnbToken work cleanly", () => {
  assert.equal(
    appendTtlZero("https://api.cnb.cool/verify/a"),
    "https://api.cnb.cool/verify/a?ttl=0",
  );
  assert.equal(
    appendTtlZero("https://api.cnb.cool/verify/a?sig=xyz"),
    "https://api.cnb.cool/verify/a?sig=xyz&ttl=0",
  );
  assert.equal(
    appendTtlZero("https://api.cnb.cool/verify/a?ttl=0"),
    "https://api.cnb.cool/verify/a?ttl=0",
  );
  assert.equal(
    sanitizeUrlForLog("https://cos.example/bucket/file.apk?X-Cos-Security-Token=SECRET123#frag"),
    "https://cos.example/bucket/file.apk",
  );

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "trime-token-test-"));
  const tokenFile = path.join(dir, "cnb.token");
  const jsonTokenFile = path.join(dir, "cnb-trime-releases.json");
  const badJsonTokenFile = path.join(dir, "bad.json");
  const missingTokenJsonFile = path.join(dir, "missing-token.json");
  try {
    fs.writeFileSync(tokenFile, "  file-secret-token\n", { mode: 0o600 });
    fs.writeFileSync(
      jsonTokenFile,
      `${JSON.stringify(
        {
          org: "csylang",
          repo: "csylang/trime-releases",
          token_name: "trime-releases-sync",
          token: "json-secret-cnb-token-value",
          scopes: ["repo-contents:rw"],
          resource_scope: "csylang/trime-releases",
          created_at: "2026-12-30T16:55:00Z",
        },
        null,
        2,
      )}\n`,
      { mode: 0o600 },
    );
    fs.writeFileSync(badJsonTokenFile, '{"token": "LEAK_NEVER_SHOULD_APPEAR"', { mode: 0o600 });
    fs.writeFileSync(missingTokenJsonFile, '{"repo": "csylang/trime-releases"}', { mode: 0o600 });

    assert.equal(
      resolveCnbToken({ tokenFile, env: { CNB_RELEASES_TOKEN: "env-token" } }),
      "file-secret-token",
    );
    assert.equal(
      resolveCnbToken({ tokenFile: jsonTokenFile, env: { CNB_RELEASES_TOKEN: "env-token" } }),
      "json-secret-cnb-token-value",
    );
    assert.equal(
      resolveCnbToken({ token: "direct-token", tokenFile: jsonTokenFile, env: { CNB_RELEASES_TOKEN: "env-token" } }),
      "direct-token",
    );
    assert.equal(resolveCnbToken({ env: { CNB_RELEASES_TOKEN: "env-token" } }), "env-token");

    assert.throws(
      () => resolveCnbToken({ tokenFile: badJsonTokenFile }),
      (err) => {
        assert.match(err.message, /invalid JSON/);
        assert.equal(err.message.includes("LEAK_NEVER_SHOULD_APPEAR"), false);
        return true;
      },
    );
    assert.throws(
      () => resolveCnbToken({ tokenFile: missingTokenJsonFile }),
      /missing a non-empty "token" field/,
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("syncCnbRelease executes 7-step contract in order (APK before update-manifest.json, PUT without Authorization)", async () => {
  const mock = await startMockCnbServer({ verifyHasQuery: false });
  const files = makeTempReleaseFiles();
  const token = "cnb-pat-secret-token-value";
  const logLines = [];

  try {
    const result = await syncCnbRelease({
      repo: DEFAULT_CNB_REPO,
      tag: "v3.3.13-ylang.11",
      apkPath: files.apkPath,
      updateJsonPath: files.updateJsonPath,
      releaseName: "Trime Wanxiang v3.3.13-ylang.11",
      body: "Release notes body",
      token,
      apiBase: mock.origin,
      webBase: mock.origin,
      skipVerify: true,
      logger: { log: (msg) => logLines.push(String(msg)) },
    });

    assert.equal(result.created, true);
    assert.equal(result.releaseId, "rel-trime-11");

    // Strictly 7 HTTP calls when skipVerify=true:
    // 1. POST /-/releases
    // 2. POST asset-upload-url (APK)
    // 3. PUT upload_url (APK) -- NO Authorization header!
    // 4. POST verify_url?ttl=0 (APK) -- Authorization + empty body
    // 5. POST asset-upload-url (update-manifest.json)
    // 6. PUT upload_url (update-manifest.json) -- NO Authorization header!
    // 7. POST verify_url?ttl=0 (update-manifest.json) -- Authorization + empty body
    assert.equal(mock.calls.length, 7);

    const createCall = mock.calls[0];
    assert.equal(createCall.method, "POST");
    assert.equal(createCall.pathname, "/csylang/trime-releases/-/releases");
    assert.equal(createCall.headers.accept, CNB_ACCEPT_HEADER);
    assert.equal(createCall.headers.authorization, `Bearer ${token}`);
    assert.deepEqual(JSON.parse(createCall.bodyText), {
      tag_name: "v3.3.13-ylang.11",
      target_commitish: "main",
      name: "Trime Wanxiang v3.3.13-ylang.11",
      body: "Release notes body",
      draft: false,
      prerelease: false,
      make_latest: "true",
    });

    // APK uploaded first
    const apkMetaCall = mock.calls[1];
    assert.equal(
      apkMetaCall.pathname,
      "/csylang/trime-releases/-/releases/rel-trime-11/asset-upload-url",
    );
    assert.deepEqual(JSON.parse(apkMetaCall.bodyText), {
      asset_name: files.apkName,
      size: files.apkBytes.byteLength,
      overwrite: true,
      ttl: 0,
    });

    const apkPutCall = mock.calls[2];
    assert.equal(apkPutCall.method, "PUT");
    assert.equal(apkPutCall.headers["content-type"], "application/octet-stream");
    assert.equal(apkPutCall.headers["content-length"], String(files.apkBytes.byteLength));
    assert.equal(apkPutCall.headers.authorization, undefined);
    assert.deepEqual(apkPutCall.bodyBytes, files.apkBytes);

    const apkVerifyCall = mock.calls[3];
    assert.equal(apkVerifyCall.method, "POST");
    assert.equal(apkVerifyCall.search, "?ttl=0");
    assert.equal(apkVerifyCall.headers.accept, CNB_ACCEPT_HEADER);
    assert.equal(apkVerifyCall.headers.authorization, `Bearer ${token}`);
    assert.equal(apkVerifyCall.bodyBytes.byteLength, 0);

    // Manifest uploaded second
    const jsonMetaCall = mock.calls[4];
    assert.equal(JSON.parse(jsonMetaCall.bodyText).asset_name, DEFAULT_MANIFEST_NAME);

    const jsonPutCall = mock.calls[5];
    assert.equal(jsonPutCall.method, "PUT");
    assert.equal(jsonPutCall.headers["content-type"], "application/octet-stream");
    assert.equal(jsonPutCall.headers.authorization, undefined);
    const uploadedManifest = JSON.parse(jsonPutCall.bodyText);
    assert.equal(
      uploadedManifest.apkUrl,
      `${mock.origin}/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${files.apkName}`,
    );
    assert.equal(uploadedManifest.mirrorUrls.includes(files.githubManifest.apkUrl), true);
    assert.equal(uploadedManifest.sha256, files.sha256);
    assert.equal(uploadedManifest.versionCode, 20261112);

    const jsonVerifyCall = mock.calls[6];
    assert.equal(jsonVerifyCall.method, "POST");
    assert.equal(jsonVerifyCall.search, "?ttl=0");
    assert.equal(jsonVerifyCall.headers.authorization, `Bearer ${token}`);
    assert.equal(jsonVerifyCall.bodyBytes.byteLength, 0);

    const joinedLogs = logLines.join("\n");
    assert.equal(joinedLogs.includes(token), false);
    assert.equal(joinedLogs.includes("TOP_SECRET_COS_TOKEN"), false);
  } finally {
    files.cleanup();
    await mock.close();
  }
});

test("syncCnbRelease handles 409/422 idempotently and appends &ttl=0 when verify_url has query", async () => {
  for (const statusCode of [409, 422]) {
    const mock = await startMockCnbServer({
      existingStatus: statusCode,
      verifyHasQuery: true,
      releaseId: `existing-${statusCode}`,
    });
    const files = makeTempReleaseFiles();
    const token = "cnb-pat-idempotent-token";

    try {
      const result = await syncCnbRelease({
        repo: DEFAULT_CNB_REPO,
        tag: "v3.3.13-ylang.11",
        apkPath: files.apkPath,
        updateJsonPath: files.updateJsonPath,
        token,
        apiBase: mock.origin,
        webBase: mock.origin,
        skipVerify: true,
        logger: { log: () => {} },
      });

      assert.equal(result.created, false);
      assert.equal(result.releaseId, `existing-${statusCode}`);
      assert.equal(mock.calls[0].method, "POST");
      assert.equal(mock.calls[1].method, "GET");
      assert.equal(
        mock.calls[1].pathname,
        "/csylang/trime-releases/-/releases/tags/v3.3.13-ylang.11",
      );

      const verifyCalls = mock.calls.filter((c) => c.pathname.startsWith("/verify/"));
      assert.equal(verifyCalls.length, 2);
      for (const vc of verifyCalls) {
        assert.equal(vc.search, "?sig=VERIFY_SECRET_SIG&ttl=0");
        assert.equal(vc.headers.authorization, `Bearer ${token}`);
      }
    } finally {
      files.cleanup();
      await mock.close();
    }
  }
});

test("syncCnbRelease never leaks signed COS query tokens or CNB token on PUT failure", async () => {
  const mock = await startMockCnbServer({ failPutStatus: 403 });
  const files = makeTempReleaseFiles();
  const token = "cnb-pat-super-secret-do-not-log";

  try {
    await assert.rejects(
      () =>
        syncCnbRelease({
          repo: DEFAULT_CNB_REPO,
          tag: "v3.3.13-ylang.11",
          apkPath: files.apkPath,
          updateJsonPath: files.updateJsonPath,
          token,
          apiBase: mock.origin,
          webBase: mock.origin,
          skipVerify: true,
          logger: { log: () => {} },
        }),
      (err) => {
        assert.match(err.message, /CNB asset PUT failed \(403\)/);
        assert.equal(err.message.includes("TOP_SECRET_COS_TOKEN"), false);
        assert.equal(err.message.includes(token), false);
        return true;
      },
    );
  } finally {
    files.cleanup();
    await mock.close();
  }
});

test("verifyCnbManifest retries 3 times with 2s/4s backoff and validates HTTP 200, versionCode, sha256, and apkUrl", async () => {
  const mock = await startMockCnbServer({ downloadManifestFailCount: 2 });
  const files = makeTempReleaseFiles();
  const recordedDelays = [];

  try {
    const syncRes = await syncCnbRelease({
      repo: DEFAULT_CNB_REPO,
      tag: "v3.3.13-ylang.11",
      apkPath: files.apkPath,
      updateJsonPath: files.updateJsonPath,
      token: "cnb-verify-token",
      apiBase: mock.origin,
      webBase: mock.origin,
      skipVerify: false,
      sleepImpl: async (ms) => {
        recordedDelays.push(ms);
      },
      logger: { log: () => {} },
    });

    assert.equal(syncRes.verified, true);
    assert.equal(syncRes.verification.attempts, 3);
    assert.deepEqual(recordedDelays, [2000, 4000]);
    assert.equal(mock.getDownloadManifestAttempts(), 3);

    // Mismatched sha256 must fail after 3 attempts
    const badDelays = [];
    await assert.rejects(
      () =>
        verifyCnbManifest({
          webBase: mock.origin,
          repo: DEFAULT_CNB_REPO,
          tag: "v3.3.13-ylang.11",
          expectedVersionCode: 20261112,
          expectedSha256: "f".repeat(64),
          expectedApkName: files.apkName,
          sleepImpl: async (ms) => {
            badDelays.push(ms);
          },
          logger: { log: () => {} },
        }),
      /sha256 mismatch/,
    );
    assert.deepEqual(badDelays, [2000, 4000]);
  } finally {
    files.cleanup();
    await mock.close();
  }
});

test("verifyApkSignatureIfAvailable skips on ENOENT and fails fast on invalid signature", () => {
  const skipped = verifyApkSignatureIfAvailable("/tmp/fake.apk", {
    execFileSyncImpl: () => {
      const err = new Error("spawn apksigner ENOENT");
      err.code = "ENOENT";
      throw err;
    },
    logger: { log: () => {} },
  });
  assert.equal(skipped.checked, false);

  assert.throws(
    () =>
      verifyApkSignatureIfAvailable("/tmp/unsigned.apk", {
        execFileSyncImpl: () => {
          const err = new Error("DOES NOT VERIFY");
          err.stderr = "DOES NOT VERIFY: No JAR signatures";
          throw err;
        },
        logger: { log: () => {} },
      }),
    /APK signature verification failed/,
  );
});

test("publishTrimeRelease syncs CNB first, writes GitHub manifest with CNB mirrorUrls, and invokes gh in APK-before-manifest order", async () => {
  const mock = await startMockCnbServer();
  const files = makeTempReleaseFiles();
  const outManifestPath = path.join(files.dir, "out", "update-manifest.json");
  const ghCommands = [];
  const callTimeline = [];

  try {
    const result = await publishTrimeRelease({
      tag: "v3.3.13-ylang.11",
      apkPath: files.apkPath,
      versionCode: 20261112,
      versionName: "3.3.13-ylang.11",
      notes: "Dual mirror release",
      cnbToken: "cnb-publish-token",
      cnbApiBase: mock.origin,
      cnbWebBase: mock.origin,
      outManifestPath,
      skipVerify: true,
      execFileSyncImpl: (bin, args) => {
        if (bin === "apksigner") {
          callTimeline.push("apksigner");
          return "Signer #1 certificate DN: CN=ylang";
        }
        if (bin === "gh") {
          ghCommands.push(args);
          if (args[0] === "release" && args[1] === "view") {
            callTimeline.push("gh:view");
            throw new Error("release not found");
          }
          if (args[0] === "release" && args[1] === "create") {
            // CNB must already have uploaded both APK and update-manifest.json BEFORE gh creates release!
            assert.equal(mock.uploadedAssets.has(files.apkName), true);
            assert.equal(mock.uploadedAssets.has(DEFAULT_MANIFEST_NAME), true);
            callTimeline.push("gh:create-apk");
            return "";
          }
          if (args[0] === "release" && args[1] === "upload") {
            callTimeline.push(`gh:upload:${path.basename(args[3])}`);
            return "";
          }
        }
        return "";
      },
      logger: { log: () => {} },
    });

    assert.equal(result.sha256, files.sha256);
    assert.equal(result.size, files.apkBytes.byteLength);
    assert.deepEqual(callTimeline, [
      "apksigner",
      "gh:view",
      "gh:create-apk",
      `gh:upload:${DEFAULT_MANIFEST_NAME}`,
    ]);

    const writtenGhManifest = JSON.parse(fs.readFileSync(outManifestPath, "utf8"));
    assert.equal(
      writtenGhManifest.apkUrl,
      `https://github.com/ylang-ylang/trime/releases/download/v3.3.13-ylang.11/${files.apkName}`,
    );
    assert.deepEqual(writtenGhManifest.mirrorUrls, [
      `${mock.origin}/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${files.apkName}`,
    ]);
    assert.equal(ghCommands.length, 3);
  } finally {
    files.cleanup();
    await mock.close();
  }
});

test("publishTrimeRelease dual-site post-publish verification checks both CNB and GitHub manifests for HTTP 200 and consistency", async () => {
  const mockCnb = await startMockCnbServer();
  const files = makeTempReleaseFiles();
  let ghUploadedManifestBuf = null;
  const ghServer = http.createServer((req, res) => {
    const expectedPath = `/ylang-ylang/trime/releases/download/v3.3.13-ylang.11/${DEFAULT_MANIFEST_NAME}`;
    if (req.method === "GET" && req.url === expectedPath && ghUploadedManifestBuf) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(ghUploadedManifestBuf);
      return;
    }
    res.writeHead(404);
    res.end("not found");
  });
  await new Promise((resolve) => ghServer.listen(0, "127.0.0.1", resolve));
  const ghOrigin = `http://127.0.0.1:${ghServer.address().port}`;

  try {
    const res = await publishTrimeRelease({
      tag: "v3.3.13-ylang.11",
      apkPath: files.apkPath,
      versionCode: 20261112,
      versionName: "3.3.13-ylang.11",
      notes: "Dual-site verified release",
      cnbToken: "cnb-dual-verify-token",
      cnbApiBase: mockCnb.origin,
      cnbWebBase: mockCnb.origin,
      githubWebBase: ghOrigin,
      skipVerify: false,
      sleepImpl: async () => {},
      execFileSyncImpl: (bin, args) => {
        if (bin === "apksigner") return "Verified";
        if (bin === "gh" && args[1] === "view") throw new Error("not found");
        if (bin === "gh" && args[1] === "upload" && args[3].endsWith(DEFAULT_MANIFEST_NAME)) {
          ghUploadedManifestBuf = fs.readFileSync(args[3]);
        }
        return "";
      },
      logger: { log: () => {} },
    });

    assert.equal(res.cnbVerification.manifest.versionCode, 20261112);
    assert.equal(res.githubVerification.manifest.versionCode, 20261112);
    assert.equal(res.cnbVerification.manifest.sha256, res.githubVerification.manifest.sha256);
    assert.equal(
      res.githubVerification.manifest.mirrorUrls[0],
      `${mockCnb.origin}/csylang/trime-releases/-/releases/download/v3.3.13-ylang.11/${files.apkName}`,
    );
  } finally {
    files.cleanup();
    await mockCnb.close();
    await new Promise((resolve) => ghServer.close(resolve));
  }
});

test("sync-cnb-release.mjs CLI entrypoint works end-to-end with JSON --token-file and post-publish verification", async () => {
  const mock = await startMockCnbServer();
  const files = makeTempReleaseFiles();
  const token = "cnb-cli-json-secret-token";
  const tokenFile = path.join(files.dir, "cnb-trime-releases.json");
  fs.writeFileSync(
    tokenFile,
    `${JSON.stringify({
      org: "csylang",
      repo: DEFAULT_CNB_REPO,
      token_name: "trime-release-bot",
      token,
      scopes: ["repo-contents:rw"],
      resource_scope: DEFAULT_CNB_REPO,
      created_at: "2026-12-30T16:55:00Z",
    })}\n`,
    { mode: 0o600 },
  );

  try {
    const scriptPath = path.resolve(
      path.dirname(new URL(import.meta.url).pathname),
      "../sync-cnb-release.mjs",
    );
    const { stdout, stderr } = await execFileAsync(process.execPath, [
      scriptPath,
      "--repo",
      DEFAULT_CNB_REPO,
      "--tag",
      "v3.3.13-ylang.11",
      "--apk",
      files.apkPath,
      "--update-json",
      files.updateJsonPath,
      "--token-file",
      tokenFile,
      "--api-base",
      mock.origin,
      "--web-base",
      mock.origin,
    ]);

    assert.equal(stderr, "");
    assert.match(stdout, /Verified update-manifest\.json/);
    assert.match(stdout, /Published v3\.3\.13-ylang\.11/);
    assert.equal(stdout.includes(token), false);
    assert.equal(stdout.includes("TOP_SECRET_COS_TOKEN"), false);
    assert.equal(mock.uploadedAssets.has(files.apkName), true);
    assert.equal(mock.uploadedAssets.has(DEFAULT_MANIFEST_NAME), true);
  } finally {
    files.cleanup();
    await mock.close();
  }
});
