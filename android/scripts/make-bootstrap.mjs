#!/usr/bin/env node
/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

// Packs the prefix (Node.js, bash, git...) and the VS Code server into the archive
// that the Android app extracts on first launch (assets/bootstrap.zip):
//
//   usr/...                          the prefix ($PREFIX)
//   usr/opt/vscode-server/...        the VS Code server (reh-web)
//   .vsdroid/symlinks.txt            "<link path>\t<target>" (zip has no symlinks)
//   .vsdroid/executables.txt         files to make executable
//   .vsdroid/version.txt             identifies the bootstrap (reinstalled when it changes)
//   .vsdroid/native-executables.txt  "<path>\t<lib name>": executables shipped in the APK
//
// Apps that target Android 10+ can't execute files of their data directory, only the
// native libraries of their APK (extracted to nativeLibraryDir). The executables given
// with --native are therefore not in the archive: they are written to --jni-dir as
// lib<name>.so files for the APK, and the app puts a launcher script at their path.
// The other programs of the prefix run through termux-exec (system linker exec).
//
// Usage: node make-bootstrap.mjs --prefix <dir> --server <dir> --out <file.zip>
//        [--native "usr/bin/node=libnode.so ..."] [--jni-dir <dir>]

import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

function parseArgs(argv) {
	const args = {};
	for (let i = 0; i < argv.length; i += 2) {
		args[argv[i].replace(/^--/, '')] = argv[i + 1];
	}
	return args;
}

const crc32 = zlib.crc32 ?? (() => {
	const table = new Uint32Array(256);
	for (let n = 0; n < 256; n++) {
		let c = n;
		for (let k = 0; k < 8; k++) {
			c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
		}
		table[n] = c >>> 0;
	}
	return (buffer) => {
		let crc = 0xffffffff;
		for (let i = 0; i < buffer.length; i++) {
			crc = table[(crc ^ buffer[i]) & 0xff] ^ (crc >>> 8);
		}
		return (crc ^ 0xffffffff) >>> 0;
	};
})();

/** Minimal streaming ZIP writer (deflate, ZIP64 for large entry counts and offsets). */
class ZipWriter {
	constructor(file) {
		this.fd = fs.openSync(file, 'w');
		this.offset = 0;
		this.entries = [];
	}

	write(buffer) {
		fs.writeSync(this.fd, buffer);
		this.offset += buffer.length;
	}

	add(name, data, { directory = false } = {}) {
		const nameBuffer = Buffer.from(directory ? name.replace(/\/?$/, '/') : name, 'utf8');
		const crc = directory ? 0 : crc32(data);
		let method = 0;
		let compressed = data;
		if (!directory && data.length > 64) {
			const deflated = zlib.deflateRawSync(data, { level: 6 });
			if (deflated.length < data.length) {
				method = 8;
				compressed = deflated;
			}
		}
		if (compressed.length >= 0xffffffff || data.length >= 0xffffffff) {
			throw new Error(`File too large for the bootstrap: ${name}`);
		}
		const localOffset = this.offset;
		const header = Buffer.alloc(30);
		header.writeUInt32LE(0x04034b50, 0);
		header.writeUInt16LE(20, 4); // version needed
		header.writeUInt16LE(0x0800, 6); // UTF-8 names
		header.writeUInt16LE(method, 8);
		header.writeUInt16LE(0, 10); // time
		header.writeUInt16LE(0x21, 12); // date (1980-01-01)
		header.writeUInt32LE(crc, 14);
		header.writeUInt32LE(compressed.length, 18);
		header.writeUInt32LE(data.length, 22);
		header.writeUInt16LE(nameBuffer.length, 26);
		header.writeUInt16LE(0, 28);
		this.write(header);
		this.write(nameBuffer);
		if (!directory) {
			this.write(compressed);
		}
		this.entries.push({ nameBuffer, crc, method, compressedSize: directory ? 0 : compressed.length, size: directory ? 0 : data.length, localOffset, directory });
	}

	close() {
		const centralOffset = this.offset;
		for (const e of this.entries) {
			const needsZip64 = e.localOffset >= 0xffffffff;
			const extra = needsZip64 ? Buffer.alloc(12) : Buffer.alloc(0);
			if (needsZip64) {
				extra.writeUInt16LE(0x0001, 0);
				extra.writeUInt16LE(8, 2);
				extra.writeBigUInt64LE(BigInt(e.localOffset), 4);
			}
			const header = Buffer.alloc(46);
			header.writeUInt32LE(0x02014b50, 0);
			header.writeUInt16LE((3 << 8) | 45, 4); // made by Unix, version 4.5
			header.writeUInt16LE(needsZip64 ? 45 : 20, 6);
			header.writeUInt16LE(0x0800, 8);
			header.writeUInt16LE(e.method, 10);
			header.writeUInt16LE(0, 12);
			header.writeUInt16LE(0x21, 14);
			header.writeUInt32LE(e.crc, 16);
			header.writeUInt32LE(e.compressedSize, 20);
			header.writeUInt32LE(e.size, 24);
			header.writeUInt16LE(e.nameBuffer.length, 28);
			header.writeUInt16LE(extra.length, 30);
			header.writeUInt16LE(0, 32); // comment
			header.writeUInt16LE(0, 34); // disk
			header.writeUInt16LE(0, 36); // internal attributes
			header.writeUInt32LE(((e.directory ? 0o40755 : 0o100644) << 16) >>> 0, 38);
			header.writeUInt32LE(needsZip64 ? 0xffffffff : e.localOffset, 42);
			this.write(header);
			this.write(e.nameBuffer);
			this.write(extra);
		}
		const centralSize = this.offset - centralOffset;
		const count = this.entries.length;
		const needsZip64 = count >= 0xffff || centralOffset >= 0xffffffff || centralSize >= 0xffffffff;
		if (needsZip64) {
			const zip64EndOffset = this.offset;
			const end64 = Buffer.alloc(56);
			end64.writeUInt32LE(0x06064b50, 0);
			end64.writeBigUInt64LE(44n, 4);
			end64.writeUInt16LE(45, 12);
			end64.writeUInt16LE(45, 14);
			end64.writeUInt32LE(0, 16);
			end64.writeUInt32LE(0, 20);
			end64.writeBigUInt64LE(BigInt(count), 24);
			end64.writeBigUInt64LE(BigInt(count), 32);
			end64.writeBigUInt64LE(BigInt(centralSize), 40);
			end64.writeBigUInt64LE(BigInt(centralOffset), 48);
			this.write(end64);
			const locator = Buffer.alloc(20);
			locator.writeUInt32LE(0x07064b50, 0);
			locator.writeUInt32LE(0, 4);
			locator.writeBigUInt64LE(BigInt(zip64EndOffset), 8);
			locator.writeUInt32LE(1, 16);
			this.write(locator);
		}
		const end = Buffer.alloc(22);
		end.writeUInt32LE(0x06054b50, 0);
		end.writeUInt16LE(0, 4);
		end.writeUInt16LE(0, 6);
		end.writeUInt16LE(Math.min(count, 0xffff), 8);
		end.writeUInt16LE(Math.min(count, 0xffff), 10);
		end.writeUInt32LE(Math.min(centralSize, 0xffffffff), 12);
		end.writeUInt32LE(Math.min(centralOffset, 0xffffffff), 16);
		end.writeUInt16LE(0, 20);
		this.write(end);
		fs.closeSync(this.fd);
	}
}

function isExecutable(file, stat, zipPath) {
	if (stat.mode & 0o111) {
		return true;
	}
	if (/^usr\/(bin|libexec)\//.test(zipPath) || /\/bin\/[^/]+$/.test(zipPath)) {
		return true;
	}
	const fd = fs.openSync(file, 'r');
	const magic = Buffer.alloc(4);
	fs.readSync(fd, magic, 0, 4, 0);
	fs.closeSync(fd);
	// ELF executables and shared objects, and scripts
	return magic.equals(Buffer.from([0x7f, 0x45, 0x4c, 0x46])) || magic.subarray(0, 2).toString() === '#!';
}

function main() {
	const args = parseArgs(process.argv.slice(2));
	const hash = createHash('sha256');
	const prefix = path.resolve(args.prefix);
	const server = path.resolve(args.server);
	const out = path.resolve(args.out);

	const natives = new Map((args.native ?? '').split(/\s+/).filter(Boolean).map(entry => {
		const [zipPath, lib] = entry.split('=');
		if (!/^lib[\w.+-]+\.so$/.test(lib ?? '')) {
			throw new Error(`Invalid --native entry ${entry}: expected <path>=lib<name>.so`);
		}
		return [zipPath, lib];
	}));
	const jniDir = args['jni-dir'] ? path.resolve(args['jni-dir']) : undefined;
	if (natives.size && !jniDir) {
		throw new Error('--native needs --jni-dir');
	}
	if (jniDir) {
		fs.rmSync(jniDir, { recursive: true, force: true });
		fs.mkdirSync(jniDir, { recursive: true });
	}
	const nativeEntries = [];
	const addNative = (zipPath, file) => {
		const lib = natives.get(zipPath);
		fs.copyFileSync(file, path.join(jniDir, lib));
		fs.chmodSync(path.join(jniDir, lib), 0o755);
		hash.update(`N${zipPath}\0${lib}\0`).update(fs.readFileSync(file));
		nativeEntries.push(`${zipPath}\t${lib}`);
		natives.delete(zipPath);
	};

	const sources = [
		{ dir: prefix, zipBase: 'usr' },
		{ dir: server, zipBase: 'usr/opt/vscode-server' },
	];

	fs.mkdirSync(path.dirname(out), { recursive: true });
	const tmpOut = `${out}.tmp`;
	const zip = new ZipWriter(tmpOut);
	const symlinks = [];
	const executables = [];
	let files = 0;

	const visit = (dir, zipDir) => {
		zip.add(zipDir, Buffer.alloc(0), { directory: true });
		for (const entry of fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
			const full = path.join(dir, entry.name);
			const zipPath = `${zipDir}/${entry.name}`;
			if (natives.has(zipPath) && (entry.isFile() || entry.isSymbolicLink())) {
				addNative(zipPath, fs.realpathSync(full));
			} else if (entry.isSymbolicLink()) {
				const target = fs.readlinkSync(full);
				symlinks.push(`${zipPath}\t${target}`);
				hash.update(`L${zipPath}\0${target}\0`);
			} else if (entry.isDirectory()) {
				visit(full, zipPath);
			} else if (entry.isFile()) {
				const stat = fs.statSync(full);
				const data = fs.readFileSync(full);
				zip.add(zipPath, data);
				hash.update(`F${zipPath}\0`).update(data);
				if (isExecutable(full, stat, zipPath)) {
					executables.push(zipPath);
				}
				if (++files % 5000 === 0) {
					console.log(`[bootstrap] ${files} files...`);
				}
			}
		}
	};

	for (const { dir, zipBase } of sources) {
		if (!fs.existsSync(dir)) {
			throw new Error(`Not found: ${dir}`);
		}
		const parts = zipBase.split('/');
		for (let i = 1; i < parts.length; i++) {
			zip.add(parts.slice(0, i).join('/'), Buffer.alloc(0), { directory: true });
		}
		visit(dir, zipBase);
	}

	if (natives.size) {
		throw new Error(`Native executables not found: ${[...natives.keys()].join(', ')}`);
	}

	const version = `${new Date().toISOString().replace(/[:.]/g, '-')}-${hash.digest('hex').slice(0, 16)}`;
	zip.add('.vsdroid', Buffer.alloc(0), { directory: true });
	zip.add('.vsdroid/symlinks.txt', Buffer.from(symlinks.join('\n') + '\n'));
	zip.add('.vsdroid/executables.txt', Buffer.from(executables.join('\n') + '\n'));
	zip.add('.vsdroid/native-executables.txt', Buffer.from(nativeEntries.join('\n') + '\n'));
	zip.add('.vsdroid/version.txt', Buffer.from(version + '\n'));
	zip.close();
	fs.renameSync(tmpOut, out);
	fs.writeFileSync(`${out}.version`, version + '\n');

	console.log(`[bootstrap] ${out}: ${files} files, ${symlinks.length} symlinks, ${nativeEntries.length} native executables, ${(fs.statSync(out).size / 1024 / 1024).toFixed(1)} MB (version ${version})`);
}

main();
