import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { agentLibrary, javaAgentJar, missingMessage } from './paths';

/**
 * Builds the JVM arguments required to attach the vlx agent to a target JVM.
 *
 * On the Java side this logic lives in `CaptureSpec` inside `vlx-gate` and is reused directly by
 * the IntelliJ plugin. Because TypeScript cannot import Java classes, this module mirrors those
 * option names and values. Automated verification checks every key in `AGENT_OPTION_KEYS` against
 * `CaptureSpec.java` to prevent drift.
 *
 * Option names originate from `vlx-agent-native/src/options.cpp` and match `vlx attach`.
 */

/** All agent option keys emitted by this module, kept in sync with CaptureSpec.java. */
export const AGENT_OPTION_KEYS = [
    'output', 'log', 'cpu', 'sampler', 'interval', 'alloc', 'locks', 'telemetry', 'heap',
];

export interface CaptureOptions {
    /** Destination path for the captured snapshot file. */
    output: string;
    interval: string;
    alloc: boolean;
    locks: boolean;
    telemetry: boolean;
    heap: boolean;
    /** Whether to pass -Djava.awt.headless=true to the target JVM. */
    headless: boolean;
}

/** Reads capture options for the next run from VS Code settings. */
export function optionsFromSettings(output: string): CaptureOptions {
    const config = vscode.workspace.getConfiguration('vlx');
    return {
        output,
        interval: config.get<string>('interval', '10ms'),
        alloc: config.get<boolean>('alloc', false),
        locks: config.get<boolean>('locks', false),
        telemetry: config.get<boolean>('telemetry', true),
        heap: config.get<boolean>('heap', false),
        headless: config.get<boolean>('headless', true),
    };
}

/**
 * Windows has no POSIX signals, so JVMTI sampling must be used there.
 * Hardcoding `signal` causes the agent to refuse to load with a generic attach failure.
 */
function defaultSampler(): string {
    return process.platform === 'win32' ? 'jvmti' : 'signal';
}

/** Builds the option string placed after `-agentpath:<lib>=`. */
export function agentOptionString(options: CaptureOptions): string {
    const parts = [
        `output=${path.resolve(options.output)}`,
        // Keep agent logging quiet so native startup config lines do not interleave with app stderr
        'log=warn',
        'cpu=true',
        `sampler=${defaultSampler()}`,
        `interval=${options.interval}`,
    ];
    if (options.alloc) {
        parts.push('alloc=true');
    }
    if (options.locks) {
        parts.push('locks=true');
    }
    if (options.telemetry) {
        parts.push('telemetry=true');
    }
    if (options.heap) {
        parts.push('heap=true');
    }
    return parts.join(',');
}

/**
 * Returns the JVM arguments to add to the target application for this profiling run.
 *
 * @throws Error if the native agent library cannot be found. Failing fast prevents the target
 *         program from launching silently without profiling attached.
 */
export function vmArgs(options: CaptureOptions): string[] {
    const library = agentLibrary();
    if (!library) {
        throw new Error(missingMessage('native agent library'));
    }
    fs.mkdirSync(path.dirname(path.resolve(options.output)), { recursive: true });

    const args = [`-agentpath:${library}=${agentOptionString(options)}`];
    if (options.headless) {
        args.push('-Djava.awt.headless=true');
    }
    return args;
}

/**
 * Builds the `-javaagent` argument for instrumentation or probes.
 * Not needed for pure sampling runs; reserved for future instrumentation/probe enablement.
 */
export function javaAgentArg(probes: string): string | undefined {
    const jar = javaAgentJar();
    return jar ? `-javaagent:${jar}=log=warn,probes=${probes || 'none'}` : undefined;
}
