#!/usr/bin/env node
/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

// Builds the Unix prefix ($PREFIX = /data/data/<applicationId>/files/usr) that the
// Android app ships: Node.js, bash, git... taken from the Termux package repository.
//
// Termux packages have /data/data/com.termux/files/usr compiled in. Since the
// application id has the same length as "com.termux", the path is replaced in place
// in every file (binaries included) without changing any offset.
//
// Works on a PC (Linux, macOS, WSL) and on Android in Termux: it only needs Node.js
// and a `tar` that reads xz archives.
//
// Usage: node fetch-termux-packages.mjs --arch arm64 --out <dir> [--cache <dir>]
//        [--app-id io.vsdroid] [--repo <url>] [--packages "bash git ..."]

import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';

const TERMUX_APP_ID = 'com.termux';
const TERMUX_DATA_DIR = `/data/data/${TERMUX_APP_ID}`;

function parseArgs(argv) {
	const args = {};
	for (let i = 0; i < argv.length; i++) {
		const arg = argv[i];
		if (!arg.startsWith('--')) {
			throw new Error(`Unexpected argument: ${arg}`);
		}
		const key = arg.slice(2);
		const value = argv[i + 1];
		if (value === undefined || value.startsWith('--')) {
			args[key] = 'true';
		} else {
			args[key] = value;
			i++;
		}
	}
	return args;
}

function log(message) {
	console.log(`[termux-packages] ${message}`);
}

const TERMUX_ARCHS = { arm64: 'aarch64', x64: 'x86_64', arm: 'arm', ia32: 'i686' };

async function download(url, attempts = 4) {
	let lastError;
	for (let attempt = 1; attempt <= attempts; attempt++) {
		try {
			const res = await fetch(url);
			if (res.status === 404) {
				return undefined;
			}
			if (!res.ok) {
				throw new Error(`HTTP ${res.status} for ${url}`);
			}
			return Buffer.from(await res.arrayBuffer());
		} catch (err) {
			lastError = err;
			const delay = 1000 * 2 ** attempt;
			log(`Download failed (${err.message}), retrying in ${delay / 1000}s...`);
			await new Promise(resolve => setTimeout(resolve, delay));
		}
	}
	throw lastError;
}

async function fetchPackagesIndex(repo, termuxArch) {
	const base = `${repo}/dists/stable/main/binary-${termuxArch}/Packages`;
	const plain = await download(base);
	if (plain) {
		return plain.toString('utf8');
	}
	const gz = await download(`${base}.gz`);
	if (gz) {
		return zlib.gunzipSync(gz).toString('utf8');
	}
	const xz = await download(`${base}.xz`);
	if (xz) {
		const result = spawnSync('xz', ['-dc'], { input: xz, maxBuffer: 1024 * 1024 * 1024 });
		if (result.status !== 0) {
			throw new Error('xz is needed to read the package index');
		}
		return result.stdout.toString('utf8');
	}
	throw new Error(`No package index found at ${base}`);
}

function parseIndex(text) {
	const packages = new Map();
	for (const stanza of text.split(/\n\s*\n/)) {
		const fields = {};
		let current;
		for (const line of stanza.split('\n')) {
			if (/^\s/.test(line) && current) {
				fields[current] += '\n' + line.trim();
				continue;
			}
			const match = /^([A-Za-z0-9-]+):\s*(.*)$/.exec(line);
			if (match) {
				current = match[1];
				fields[current] = match[2];
			}
		}
		if (fields.Package) {
			packages.set(fields.Package, fields);
			for (const provided of (fields.Provides ?? '').split(',').map(p => p.trim().split(/\s/)[0]).filter(Boolean)) {
				if (!packages.has(provided)) {
					packages.set(provided, fields);
				}
			}
		}
	}
	return packages;
}

function dependenciesOf(pkg) {
	const deps = [];
	for (const field of ['Pre-Depends', 'Depends']) {
		for (const clause of (pkg[field] ?? '').split(',')) {
			const alternatives = clause.split('|').map(a => a.trim().split(/[\s(]/)[0]).filter(Boolean);
			if (alternatives.length) {
				deps.push(alternatives);
			}
		}
	}
	return deps;
}

function resolvePackages(index, roots) {
	const resolved = new Map();
	const queue = [...roots];
	while (queue.length) {
		const name = queue.shift();
		const alternatives = Array.isArray(name) ? name : [name];
		const found = alternatives.map(a => index.get(a)).find(Boolean);
		if (!found) {
			log(`WARNING: package not found in the repository: ${alternatives.join(' | ')}`);
			continue;
		}
		if (resolved.has(found.Package)) {
			continue;
		}
		resolved.set(found.Package, found);
		queue.push(...dependenciesOf(found));
	}
	return [...resolved.values()];
}

/** Reads the members of an `ar` archive (the container format of .deb files). */
function readAr(buffer) {
	if (buffer.toString('latin1', 0, 8) !== '!<arch>\n') {
		throw new Error('Not a .deb (ar) archive');
	}
	const members = [];
	let offset = 8;
	while (offset + 60 <= buffer.length) {
		const name = buffer.toString('latin1', offset, offset + 16).trim().replace(/\/$/, '');
		const size = parseInt(buffer.toString('latin1', offset + 48, offset + 58).trim(), 10);
		const start = offset + 60;
		members.push({ name, data: buffer.subarray(start, start + size) });
		offset = start + size + (size % 2);
	}
	return members;
}

function extractDeb(debBuffer, destination, tmpDir) {
	const data = readAr(debBuffer).find(m => m.name.startsWith('data.tar'));
	if (!data) {
		throw new Error('No data.tar in .deb');
	}
	const tarFile = path.join(tmpDir, data.name);
	fs.writeFileSync(tarFile, data.data);
	const args = ['-xf', tarFile, '-C', destination];
	if (data.name.endsWith('.xz')) {
		args.unshift('-J');
	} else if (data.name.endsWith('.gz')) {
		args.unshift('-z');
	} else if (data.name.endsWith('.zst')) {
		args.unshift('--zstd');
	}
	const result = spawnSync('tar', args, { stdio: 'inherit' });
	fs.rmSync(tarFile, { force: true });
	if (result.status !== 0) {
		throw new Error(`tar failed to extract ${data.name}`);
	}
}

function* walk(dir) {
	for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
		const full = path.join(dir, entry.name);
		if (entry.isDirectory()) {
			yield* walk(full);
		} else {
			yield { full, entry };
		}
	}
}

/**
 * Replaces the data directory of Termux with the one of the app everywhere, in place (same
 * length): /data/data/com.termux (the prefix, $HOME...) and /data/user/0/com.termux (the
 * default data directory of termux-exec and of other tools), so that nothing in the APK
 * refers to the Termux app.
 */
function relocatePrefix(prefix, appId) {
	const pairs = ['/data/data/', '/data/user/0/'].map(base => ({
		from: Buffer.from(`${base}${TERMUX_APP_ID}`),
		to: Buffer.from(`${base}${appId}`),
	}));
	if (appId.length !== TERMUX_APP_ID.length) {
		throw new Error(`The application id "${appId}" must have exactly ${TERMUX_APP_ID.length} characters, like "${TERMUX_APP_ID}"`);
	}
	let patched = 0;
	for (const { full, entry } of walk(prefix)) {
		if (entry.isSymbolicLink()) {
			let target = fs.readlinkSync(full);
			const original = target;
			for (const { from, to } of pairs) {
				target = target.split(from.toString()).join(to.toString());
			}
			if (target !== original) {
				fs.unlinkSync(full);
				fs.symlinkSync(target, full);
			}
			continue;
		}
		if (!entry.isFile()) {
			continue;
		}
		const content = fs.readFileSync(full);
		let changed = false;
		for (const { from, to } of pairs) {
			let index = content.indexOf(from);
			while (index !== -1) {
				to.copy(content, index);
				changed = true;
				index = content.indexOf(from, index + to.length);
			}
		}
		if (!changed) {
			continue;
		}
		const mode = fs.statSync(full).mode;
		fs.chmodSync(full, mode | 0o200);
		fs.writeFileSync(full, content);
		fs.chmodSync(full, mode);
		patched++;
	}
	log(`Relocated ${patched} files to the data directory of ${appId}`);
}

/** Removes what the app does not need, to keep the APK small. */
function prune(prefix) {
	for (const dir of ['share/doc', 'share/man', 'share/info', 'share/locale', 'share/bash-completion/completions/_disabled', 'var/cache']) {
		fs.rmSync(path.join(prefix, dir), { recursive: true, force: true });
	}
	for (const { full, entry } of walk(prefix)) {
		if (entry.isFile() && full.endsWith('.a')) {
			fs.rmSync(full, { force: true });
		}
	}
}

async function main() {
	const args = parseArgs(process.argv.slice(2));
	const arch = args.arch ?? 'arm64';
	const termuxArch = TERMUX_ARCHS[arch];
	if (!termuxArch) {
		throw new Error(`Unsupported architecture: ${arch} (supported: ${Object.keys(TERMUX_ARCHS).join(', ')})`);
	}
	const out = path.resolve(args.out ?? `.build/android/prefix-${arch}`);
	const cache = path.resolve(args.cache ?? path.join(path.dirname(out), `termux-cache-${arch}`));
	const appId = args['app-id'] ?? 'io.vsdroid';
	const repo = (args.repo ?? 'https://packages-cf.termux.dev/apt/termux-main').replace(/\/$/, '');
	const nodePackage = args['node-package'] ?? 'nodejs-lts';
	const requested = [nodePackage, ...(args.packages ?? '').split(/[\s,]+/).filter(Boolean)];

	log(`Architecture: ${arch} (${termuxArch}), application id: ${appId}`);
	log(`Fetching the package index from ${repo}...`);
	const index = parseIndex(await fetchPackagesIndex(repo, termuxArch));
	const packages = resolvePackages(index, requested);
	log(`${packages.length} packages: ${packages.map(p => p.Package).join(' ')}`);

	fs.mkdirSync(cache, { recursive: true });
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'vsdroid-'));
	const extractRoot = path.join(tmp, 'root');
	fs.mkdirSync(extractRoot, { recursive: true });

	try {
		for (const pkg of packages) {
			const debPath = path.join(cache, path.basename(pkg.Filename));
			let deb = fs.existsSync(debPath) ? fs.readFileSync(debPath) : undefined;
			const checksum = pkg.SHA256;
			if (deb && checksum && createHash('sha256').update(deb).digest('hex') !== checksum) {
				deb = undefined;
			}
			if (!deb) {
				log(`Downloading ${pkg.Package} ${pkg.Version}...`);
				deb = await download(`${repo}/${pkg.Filename}`);
				if (!deb) {
					throw new Error(`Not found: ${repo}/${pkg.Filename}`);
				}
				if (checksum && createHash('sha256').update(deb).digest('hex') !== checksum) {
					throw new Error(`Checksum mismatch for ${pkg.Filename}`);
				}
				fs.writeFileSync(debPath, deb);
			}
			extractDeb(deb, extractRoot, tmp);
		}

		const extractedPrefix = path.join(extractRoot, 'data', 'data', TERMUX_APP_ID, 'files', 'usr');
		if (!fs.existsSync(path.join(extractedPrefix, 'bin', 'node'))) {
			throw new Error('Node.js was not found in the extracted packages');
		}

		fs.rmSync(out, { recursive: true, force: true });
		fs.mkdirSync(path.dirname(out), { recursive: true });
		fs.cpSync(extractedPrefix, path.join(out, 'usr'), { recursive: true, verbatimSymlinks: true });

		const prefix = path.join(out, 'usr');
		prune(prefix);
		relocatePrefix(prefix, appId);
		fs.mkdirSync(path.join(prefix, 'tmp'), { recursive: true });
		fs.mkdirSync(path.join(prefix, 'etc'), { recursive: true });

		const node = packages.find(p => p.Package === nodePackage);
		const nodeVersion = node.Version.replace(/^\d+:/, '').replace(/-\d+$/, '').replace(/~.*$/, '');
		fs.writeFileSync(path.join(out, 'node-version.txt'), nodeVersion + '\n');
		fs.writeFileSync(path.join(prefix, 'etc', 'vsdroid-packages.txt'), packages.map(p => `${p.Package} ${p.Version}`).sort().join('\n') + '\n');
		log(`Prefix ready in ${prefix} (Node.js ${nodeVersion})`);
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
}

main().catch(err => {
	console.error(`[termux-packages] ERROR: ${err.stack ?? err}`);
	process.exit(1);
});
