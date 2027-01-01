import { copyFileSync, existsSync, mkdirSync, statSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = dirname(__filename);
const rootDir = resolve(__dirname, '..');

const sourceHtml = resolve(rootDir, 'index.html');
const webDir = resolve(rootDir, 'www');
const targetHtml = resolve(webDir, 'index.html');

if (!existsSync(sourceHtml)) {
  console.error(`ERROR: Source file not found at ${sourceHtml}`);
  process.exit(1);
}

mkdirSync(webDir, { recursive: true });
copyFileSync(sourceHtml, targetHtml);

const sourceSize = statSync(sourceHtml).size;
const targetSize = statSync(targetHtml).size;

if (sourceSize !== targetSize) {
  console.error(`ERROR: Copied www/index.html size (${targetSize}) does not match index.html (${sourceSize}).`);
  process.exit(1);
}

console.log(`Prepared offline web bundle: copied index.html (${sourceSize} bytes) -> www/index.html untouched.`);
