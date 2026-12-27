# Security Policy

## Supported Versions

Security fixes are applied to the latest `1.x` release line on `main` (and upcoming changes on `dev`).

| Version | Supported |
| ------- | --------- |
| 1.0.x   | Yes       |
| < 1.0   | No        |

## Security Model Overview

- **Local-only listening by default:** `vlx-server` (`127.0.0.1:19870`), the live agent ingestion port (`127.0.0.1:19871`), and the IDE helper server (`127.0.0.1:19882`) bind strictly to IPv4 loopback unless explicitly configured otherwise.
- **Authenticated live agent channel:** Live agent sessions authenticate using a randomly generated per-server token stored in a `0600` (POSIX) or owner-only ACL (Windows) file, passed via `token=@<path>` or `--token-file` so tokens are not exposed in process argument listings.
- **Read-only MBean protection:** Passing `mbeanreadonly=true` blocks attribute writes and MBean operation invocations on live targets.
- **Payload privacy boundaries:** Subprocess probes record only the executable name (never command-line arguments), and AI/LLM probes record only action, model name, and token counts (never prompts or completions).

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Instead, report vulnerabilities privately through GitHub Security Advisories:

- **Report privately:** <https://github.com/vlinx-io/vlx-profiler/security/advisories/new>

Please include:

1. Affected component (`vlx-agent-native`, `vlx-agent-java`, `vlx-server`, `vlx-cli`, `vlx-web`, or IDE/build plugins) and version/commit.
2. Target OS, CPU architecture, and JDK vendor/version.
3. Minimal reproduction steps or proof-of-concept and an explanation of the impact.

We aim to acknowledge reports within 72 hours and coordinate disclosure once a fix is available.
