const http = require("node:http");
const { createHash } = require("node:crypto");
const { createReadStream } = require("node:fs");
const { stat } = require("node:fs/promises");
const path = require("node:path");

const bindIp = "127.0.0.1";
const bindPort = 17751;
const apkPath = path.resolve(process.argv[2] || path.join(__dirname, "..", "ota-candidate.apk"));
const project = "/zxr1154/XiaoRuiAssistant";
const tag = "4.0.2-debug";
const assetName = "XiaoRuiAssistant-v4.0.2-debug.apk";
const ghAsset = project + "/releases/download/" + tag + "/" + assetName;
const cdnPath = "/ota-emulator-test/" + assetName;
const cdnHost = "release-assets.githubusercontent.com";
let cached;

function sendJson(response, status, value) {
    const json = JSON.stringify(value);
    response.writeHead(status, { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(json) });
    response.end(json);
}

async function apkInfo() {
    const status = await stat(apkPath);
    if (!status.isFile() || status.size === 0 || status.size > 256 * 1024 * 1024) throw new Error("invalid fixture APK");
    if (cached?.size === status.size && cached?.mtimeMs === status.mtimeMs) return cached;
    const hash = createHash("sha256");
    for await (const bytes of createReadStream(apkPath)) hash.update(bytes);
    cached = { size: status.size, mtimeMs: status.mtimeMs, hash: hash.digest("hex") };
    return cached;
}

const server = http.createServer(async (request, response) => {
    const host = request.headers["x-xiaorui-ota-host"];
    if (request.method !== "GET" || typeof request.url !== "string" || !request.url.startsWith("/")) {
        response.writeHead(405).end();
        return;
    }
    const url = new URL(request.url, "http://127.0.0.1");
    console.log(new Date().toISOString(), request.method, host ?? "-", url.pathname);
    try {
        if (host === "api.github.com" && url.pathname === "/repos" + project + "/releases" &&
            url.searchParams.get("per_page") === "100" && url.searchParams.get("page") === "1") {
            const apk = await apkInfo();
            sendJson(response, 200, [{
                tag_name: tag,
                draft: false,
                prerelease: true,
                html_url: "https://github.com" + project + "/releases/tag/" + tag,
                assets: [{
                    name: assetName,
                    state: "uploaded",
                    size: apk.size,
                    browser_download_url: "https://github.com" + ghAsset,
                    digest: "sha256:" + apk.hash,
                }],
            }]);
        } else if (host === "github.com" && url.pathname === ghAsset && url.search === "") {
            response.writeHead(302, { Location: "https://" + cdnHost + cdnPath }).end();
        } else if (host === cdnHost && url.pathname === cdnPath && url.search === "") {
            const apk = await apkInfo();
            response.writeHead(200, {
                "Content-Type": "application/vnd.android.package-archive",
                "Content-Length": apk.size,
            });
            createReadStream(apkPath).on("error", (error) => response.destroy(error)).pipe(response);
        } else {
            sendJson(response, 404, { error: "unexpected fixture route" });
        }
    } catch (error) {
        console.error("Fixture request failed:", error.message);
        if (!response.headersSent) sendJson(response, 503, { error: "fixture unavailable" });
        else response.destroy();
    }
});
server.listen(bindPort, bindIp, () => console.log("OTA fixture listening at " + bindIp + ":" + bindPort));
