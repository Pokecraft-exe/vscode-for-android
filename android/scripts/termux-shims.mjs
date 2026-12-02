#!/usr/bin/env node
/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

// Builds in Termux run on Node.js with process.platform === 'android'. Some build tools
// pick their native binary from a package named <base>-<platform>-<arch>, which is not
// published for android, although the Linux binary is statically linked and runs on
// Android as is. This installs the Linux package under the android name, next to the
// tool in pnpm's virtual store (node_modules/.pnpm/<id>/node_modules/).
//
// Usage: node termux-shims.mjs <repository root> [arm64|x64]

import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

// Tools whose Linux binaries are static: TypeScript 7 (tsgo, a Go binary)
const SHIMS = [
	{ name: 'typescript', base: '@typescript/typescript' },
];

const root = path.resolve(process.argv[2] ?? '.');
const arch = process.argv[3] ?? process.arch;

function log(message) {
	console.log(`[termux-shims] ${message}`);
}

function installAlias(storeNodeModules, linuxPackage, version, androidPackage) {
	const target = path.join(storeNodeModules, androidPackage);
	if (fs.existsSync(path.join(target, 'package.json'))) {
		return false;
	}
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'vsdroid-shim-'));
	try {
		log(`Installing ${linuxPackage}@${version} as ${androidPackage}...`);
		const env = { ...process.env };
		delete env.npm_config_package_import_method; // pnpm only, npm warns about it
		const pack = spawnSync('npm', ['pack', `${linuxPackage}@${version}`, '--silent'], { cwd: tmp, encoding: 'utf8', env });
		const tarball = pack.stdout?.trim().split('\n').pop();
		if (pack.status !== 0 || !tarball) {
			throw new Error(`npm pack ${linuxPackage}@${version} failed: ${pack.stderr}`);
		}
		const untar = spawnSync('tar', ['-xzf', tarball], { cwd: tmp, stdio: 'inherit' });
		if (untar.status !== 0) {
			throw new Error(`Could not extract ${tarball}`);
		}
		fs.mkdirSync(path.dirname(target), { recursive: true });
		fs.cpSync(path.join(tmp, 'package'), target, { recursive: true });
		return true;
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
}

const store = path.join(root, 'node_modules', '.pnpm');
if (!fs.existsSync(store)) {
	log(`No pnpm store in ${root}, nothing to do`);
	process.exit(0);
}

let installed = 0;
for (const entry of fs.readdirSync(store)) {
	for (const shim of SHIMS) {
		if (!entry.startsWith(`${shim.name}@`)) {
			continue;
		}
		const storeNodeModules = path.join(store, entry, 'node_modules');
		const packageJsonPath = path.join(storeNodeModules, shim.name, 'package.json');
		if (!fs.existsSync(packageJsonPath)) {
			continue;
		}
		const pkg = JSON.parse(fs.readFileSync(packageJsonPath, 'utf8'));
		const linuxPackage = `${shim.base}-linux-${arch}`;
		const version = pkg.optionalDependencies?.[linuxPackage];
		if (!version) {
			continue; // not a version with per-platform binaries
		}
		if (installAlias(storeNodeModules, linuxPackage, version, `${shim.base}-android-${arch}`)) {
			installed++;
		}
	}
}
log(installed ? `${installed} package(s) installed` : 'Up to date');
