/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

import ansiColors from 'ansi-colors';
import * as cp from 'child_process';
import { through } from './streams.ts';
import fancyLog from 'fancy-log';
import { createRequire } from 'module';
import * as path from 'path';

const root = path.dirname(path.dirname(import.meta.dirname));
const ansiRegex = /[\u001b\u009b][[()#;?]*(?:[0-9]{1,4}(?:;[0-9]{0,4})*)?[0-9A-ORZcf-nqry=><]/g;
const timestampRegex = /^\[\d{2}:\d{2}:\d{2}\]\s*/;

/**
 * Absolute path to the TypeScript 7 (native) compiler entrypoint. TS7 is
 * installed under the `@typescript/native` alias, a package name that only
 * exists at the repository root and never collides with the `typescript`
 * (<= 6.x) that individual extensions install locally. Resolving it explicitly
 * and invoking it via `node` guarantees we always run TS7, regardless of the
 * node_modules layout of the project being compiled.
 */
const ts7TscPath = path.join(path.dirname(createRequire(import.meta.url).resolve('@typescript/native/package.json')), 'bin', 'tsc');

/**
 * On Android (builds in Termux, see android/README.md), the native compiler can't run:
 * at startup it calls fanotify_init, which the seccomp filter of Android apps kills with
 * SIGSYS. Use the JavaScript TypeScript 6 compiler of the repository root instead (the
 * `typescript` dependency), or set VSCODE_BUILD_TSC=tsc6 to do so on other platforms.
 */
const useTs6 = (process.platform as string) === 'android' || process.env['VSCODE_BUILD_TSC'] === 'tsc6';
const ts6TscPath = path.join(path.dirname(createRequire(import.meta.url).resolve('typescript/package.json')), 'lib', 'tsc.js');

export function spawnTsgo(projectPath: string, config: { taskName: string; noEmit?: boolean }, onComplete?: () => Promise<void> | void): Promise<void> {
	function runReporter(output: string) {
		const lines = (output || '').split('\n');
		const errorLines = lines.filter(line => /error \w+:/.test(line));
		fancyLog(`Finished ${ansiColors.green(config.taskName)} ${projectPath} with ${errorLines.length} errors.`);
		for (const line of errorLines) {
			fancyLog(line);
		}
	}

	const args = [useTs6 ? ts6TscPath : ts7TscPath, '--project', projectPath, '--pretty', 'false', '--incremental'];
	if (config.noEmit) {
		// Emitting builds delete their build info before compiling, so concurrent type checks need a separate cache.
		const tsBuildInfoFile = path.join(path.dirname(projectPath), `${path.basename(projectPath, '.json')}.typecheck.tsbuildinfo`);
		args.push('--noEmit', '--tsBuildInfoFile', tsBuildInfoFile);
		if (useTs6) {
			// TypeScript 7 accepts imports of .tsx files (extensions/copilot) without this option
			args.push('--allowImportingTsExtensions');
		}
	} else {
		args.push('--sourceMap', '--inlineSources');
	}
	if (useTs6) {
		// The JavaScript compiler needs more than Node.js' default heap for the big projects
		// (extensions/copilot): VSCODE_BUILD_TSC_MEMORY in MB, 4096 by default
		args.unshift(`--max-old-space-size=${process.env['VSCODE_BUILD_TSC_MEMORY'] || '4096'}`);
	}
	const child = cp.spawn(process.execPath, args, {
		cwd: root,
		stdio: ['ignore', 'pipe', 'pipe']
	});

	let stdoutData = '';
	let stderrData = '';

	child.stdout?.on('data', (data: Buffer) => {
		stdoutData += data.toString();
	});
	child.stderr?.on('data', (data: Buffer) => {
		stderrData += data.toString();
	});

	return new Promise<void>((resolve, reject) => {
		child.on('exit', (code, signal) => {
			const allOutput = stdoutData + '\n' + stderrData;
			const lines = allOutput
				.split(/\r?\n/)
				.map(line => line.replace(ansiRegex, '').trim())
				.map(line => line.replace(timestampRegex, ''))
				.filter(line => line.length > 0)
				.filter(line => !/Starting compilation|File change detected|Compilation complete/i.test(line));

			runReporter(lines.join('\n'));

			if (code === 0) {
				Promise.resolve().then(() => onComplete?.()).then(() => resolve(), reject);
			} else {
				if (!lines.some(line => /error \w+:/.test(line))) {
					// Not a compilation error (for example tsgo could not start): show its output
					for (const line of lines) {
						fancyLog(ansiColors.red(line));
					}
				}
				reject(new Error(`tsgo exited with code ${code ?? `unknown (${signal ?? 'no signal'})`}`));
			}
		});

		child.on('error', err => {
			reject(err);
		});
	});
}

export function createTsgoStream(projectPath: string, config: { taskName: string; noEmit?: boolean }, onComplete?: () => Promise<void> | void): NodeJS.ReadWriteStream {
	const stream = through();

	spawnTsgo(projectPath, config, onComplete).then(() => {
		stream.emit('end');
	}).catch(err => {
		stream.emit('error', err);
	});

	return stream;
}
