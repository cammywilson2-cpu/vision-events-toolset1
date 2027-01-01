import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = dirname(__filename);
const rootDir = resolve(__dirname, '..');

const APP_NAME = 'Vision Events Toolset';
const PACKAGE_ID = 'com.visioneventsglasgow.toolset';
const PACKAGE_PATH = PACKAGE_ID.replace(/\./g, '/');

const androidDir = resolve(rootDir, 'android');
const appMainDir = resolve(androidDir, 'app', 'src', 'main');
const nativeDir = resolve(rootDir, 'native', 'android');

if (!existsSync(appMainDir)) {
  console.error('ERROR: Android platform directory not found. Run "npx cap add android" first.');
  process.exit(1);
}

function copyDirectoryRecursive(srcDir, destDir) {
  if (!existsSync(srcDir)) return;
  mkdirSync(destDir, { recursive: true });
  for (const entry of readdirSync(srcDir)) {
    const srcPath = join(srcDir, entry);
    const destPath = join(destDir, entry);
    if (statSync(srcPath).isDirectory()) {
      copyDirectoryRecursive(srcPath, destPath);
    } else {
      copyFileSync(srcPath, destPath);
    }
  }
}

// 1. Install native MainActivity.java (PrintManager + Downloads bridge + safe-area insets)
const srcMainActivity = resolve(nativeDir, 'MainActivity.java');
const destMainActivity = resolve(appMainDir, 'java', PACKAGE_PATH, 'MainActivity.java');
mkdirSync(dirname(destMainActivity), { recursive: true });
copyFileSync(srcMainActivity, destMainActivity);
console.log(`Installed native MainActivity.java -> ${destMainActivity}`);

// 2. Install adaptive launcher icon vector resources
const srcResDir = resolve(nativeDir, 'res');
const destResDir = resolve(appMainDir, 'res');
copyDirectoryRecursive(srcResDir, destResDir);
console.log('Installed Vision Events adaptive icon resources.');

// 3. Patch AndroidManifest.xml: lock portrait orientation + legacy Android <= 9 Downloads permission
const manifestPath = resolve(appMainDir, 'AndroidManifest.xml');
let manifest = readFileSync(manifestPath, 'utf8');

// Ensure MainActivity is locked to portrait orientation
const mainActivityRegex = /<activity\b[^>]*android:name="[^"]*MainActivity"[^>]*>/s;
const match = manifest.match(mainActivityRegex);
if (!match) {
  console.error('ERROR: Could not locate MainActivity declaration in AndroidManifest.xml');
  process.exit(1);
}

let activityTag = match[0];
if (/android:screenOrientation\s*=/.test(activityTag)) {
  activityTag = activityTag.replace(/android:screenOrientation\s*=\s*"[^"]*"/, 'android:screenOrientation="portrait"');
} else {
  activityTag = activityTag.replace(/>$/, '\n            android:screenOrientation="portrait">');
}
manifest = manifest.replace(mainActivityRegex, activityTag);

// Ensure WRITE_EXTERNAL_STORAGE (maxSdkVersion="28") exists for legacy Android 7-9 Downloads fallback
const legacyStoragePerm =
  '    <uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="28" />';
if (!manifest.includes('android.permission.WRITE_EXTERNAL_STORAGE')) {
  manifest = manifest.replace(
    '</manifest>',
    `${legacyStoragePerm}\n</manifest>`
  );
}

writeFileSync(manifestPath, manifest, 'utf8');
console.log('Configured AndroidManifest.xml (portrait orientation + legacy API <= 28 storage permission).');

// 4. Verify strings.xml carries exact App Name and Package ID
const stringsPath = resolve(appMainDir, 'res', 'values', 'strings.xml');
if (existsSync(stringsPath)) {
  let stringsXml = readFileSync(stringsPath, 'utf8');
  stringsXml = stringsXml
    .replace(/<string name="app_name">[^<]*<\/string>/, `<string name="app_name">${APP_NAME}</string>`)
    .replace(/<string name="title_activity_main">[^<]*<\/string>/, `<string name="title_activity_main">${APP_NAME}</string>`)
    .replace(/<string name="package_name">[^<]*<\/string>/, `<string name="package_name">${PACKAGE_ID}</string>`)
    .replace(/<string name="custom_url_scheme">[^<]*<\/string>/, `<string name="custom_url_scheme">${PACKAGE_ID}</string>`);
  writeFileSync(stringsPath, stringsXml, 'utf8');
  console.log('Verified res/values/strings.xml app name and package identifiers.');
}

// 5. Append optional CI release signing & dynamic version override hook in android/app/build.gradle
const appBuildGradlePath = resolve(androidDir, 'app', 'build.gradle');
const gradleMarker = '// --- Vision Events Toolset: optional CI release signing & versioning ---';
let appBuildGradle = readFileSync(appBuildGradlePath, 'utf8');

if (!appBuildGradle.includes(gradleMarker)) {
  const gradleAddon = `
${gradleMarker}
android {
    if (System.getenv("APP_VERSION_CODE")) {
        defaultConfig {
            versionCode System.getenv("APP_VERSION_CODE").toInteger()
        }
    }
    if (System.getenv("APP_VERSION_NAME")) {
        defaultConfig {
            versionName System.getenv("APP_VERSION_NAME")
        }
    }
    if (System.getenv("ANDROID_KEYSTORE_PATH")) {
        signingConfigs {
            release {
                storeFile file(System.getenv("ANDROID_KEYSTORE_PATH"))
                storePassword System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias System.getenv("ANDROID_KEY_ALIAS")
                keyPassword System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
        buildTypes {
            release {
                signingConfig signingConfigs.release
            }
        }
    }
}
`;
  appBuildGradle = `${appBuildGradle.trimEnd()}\n${gradleAddon}`;
  writeFileSync(appBuildGradlePath, appBuildGradle, 'utf8');
  console.log('Configured optional CI release signing & versioning hook in android/app/build.gradle.');
}
