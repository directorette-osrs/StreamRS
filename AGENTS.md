# StreamRS project instructions

- When interacting with Cloudflare, use the cf CLI unless the project has a Wrangler configuration file.
- Whenever a change is ready for the user to test, include the exact copy-pasteable commands in the final response, even if the commands are unchanged or already documented. Show any required setup commands in order and identify which terminal to use for each long-running process.
- Always include the output filter in any RuneLite launch command provided to the user. On Windows, use Gradle's `--quiet --console=plain`, forward stderr to the console, and show only the StreamRS status and diagnostics, recorder POSTs, and `Player completed` output relevant to the test. Use the PowerShell filter under **Run the loopback fixture on Windows** in `README.md` and narrow its output when appropriate for the test.
