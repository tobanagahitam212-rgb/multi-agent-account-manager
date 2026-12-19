import { cpSync, existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from "node:fs";

// Runs from tauri.android.conf.json beforeDevCommand/beforeBuildCommand, i.e.
// AFTER any CI step that patches the generated Android project. This script is
// therefore the last word on the launcher label: every locale variant gets the
// productName from tauri.conf.json, and a leftover Diehao/叠号 anywhere in the
// generated resources or manifest fails the build instead of shipping.
const source = new URL("../src-tauri/icons/android/", import.meta.url);
const destination = new URL("../src-tauri/gen/android/app/src/main/res/", import.meta.url);
const manifestPath = new URL("../src-tauri/gen/android/app/src/main/AndroidManifest.xml", import.meta.url);
const configPath = new URL("../src-tauri/tauri.conf.json", import.meta.url);
const { productName } = JSON.parse(readFileSync(configPath, "utf8"));
const appLabel = (productName || "Multi Muse")
  .replaceAll("&", "&amp;")
  .replaceAll("<", "&lt;")
  .replaceAll(">", "&gt;");

cpSync(source, destination, { recursive: true });

const replaceLabels = (xml) =>
  xml
    .replace(
      /(<string name="(?:app_name|main_activity_title)">)[^<]*(<\/string>)/g,
      (_match, openingTag, closingTag) => `${openingTag}"${appLabel}"${closingTag}`,
    )
    .replaceAll("Muse Multi App", appLabel)
    .replaceAll("Diehao", appLabel)
    .replaceAll("叠号", appLabel);

// Default values/strings.xml must exist for the zh copy below; Tauri's
// android init generates it, so only rewrite what is actually there.
const resEntries = existsSync(destination) ? readdirSync(destination, { withFileTypes: true }) : [];
let baseStrings = null;
for (const entry of resEntries) {
  if (!entry.isDirectory() || !entry.name.startsWith("values")) continue;
  const stringsPath = new URL(`${entry.name}/strings.xml`, destination);
  if (!existsSync(stringsPath)) continue;
  const rewritten = replaceLabels(readFileSync(stringsPath, "utf8"));
  writeFileSync(stringsPath, rewritten);
  if (entry.name === "values") baseStrings = rewritten;
}

if (baseStrings !== null) {
  const zhDir = new URL("values-zh/", destination);
  mkdirSync(zhDir, { recursive: true });
  writeFileSync(new URL("strings.xml", zhDir), baseStrings);
}

// Shortcut/splash/notification resources and the manifest can also carry a
// hardcoded label; scrub and then assert the whole generated tree is clean.
const xmlFiles = [];
const collectXml = (dirUrl) => {
  if (!existsSync(dirUrl)) return;
  for (const entry of readdirSync(dirUrl, { withFileTypes: true })) {
    const child = new URL(entry.name + (entry.isDirectory() ? "/" : ""), dirUrl);
    if (entry.isDirectory()) collectXml(child);
    else if (entry.name.endsWith(".xml")) xmlFiles.push(child);
  }
};
collectXml(destination);
if (existsSync(manifestPath)) xmlFiles.push(manifestPath);

const branded = [];
for (const file of xmlFiles) {
  const xml = readFileSync(file, "utf8");
  if (xml.includes("Muse Multi App") || xml.includes("Diehao") || xml.includes("叠号")) {
    writeFileSync(file, replaceLabels(xml));
  }
  const after = readFileSync(file, "utf8");
  if (after.includes("Muse Multi App") || after.includes("Diehao") || after.includes("叠号")) branded.push(file.pathname);
}
if (branded.length > 0) {
  throw new Error(`Android launcher/resources still branded with an old app name in: ${branded.join(", ")}`);
}
console.log(`Android launcher label set to "${productName || "Multi Muse"}" for all locales`);
