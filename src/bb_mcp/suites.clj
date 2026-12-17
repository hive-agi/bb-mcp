(ns bb-mcp.suites
  "The names of the test suites, and nothing else: it requires none of them,
   so every runner on every runtime can load it.")

(def portable
  "Suites every runtime must run. Nothing here names a host primitive."
  ['bb-mcp.tool-test
   'bb-mcp.acp-test
   'bb-mcp.tools.dynamic-test
   'bb-mcp.tools.hive.compact-test
   'bb-mcp.tools.always-load-test
   'bb-mcp.tools.route-map-test
   'bb-mcp.tools.nrepl-test
   'bb-mcp.protocol-test
   'bb-mcp.prompts-test
   'bb-mcp.wire.bencode-test
   'bb-mcp.wire.bencode-props-test
   'bb-mcp.wire.bencode-mutation-test
   'bb-mcp.host.conformance-test
   'bb-mcp.host.json-props-test
   'bb-mcp.core-test
   'bb-mcp.concurrent-test
   'bb-mcp.guard-test
   'bb-mcp.piggyback-test
   'bb-mcp.sense-test
   'bb-mcp.hive-port-test
   'bb-mcp.tools.bash.remote-test
   'bb-mcp.async-test
   'bb-mcp.resources-test
   'bb-mcp.resources-policy-test
   'bb-mcp.skills-test
   'bb-mcp.skills-wire-test
   'bb-mcp.skills-conformance-test
   'bb-mcp.tool-sources-test
   'bb-mcp.runtime-deps-test
   'bb-mcp.cljw-suite-test])

(def host
  "Suites whose SUBJECT is a host primitive some runtime may not have. A
   runtime that cannot load one is told so by name: a suite that quietly
   vanishes is a falling assertion count, and that reads as green."
  ['bb-mcp.tools.nrepl-socket-test
   'bb-mcp.tools.bash-test
   'bb-mcp.tools.bash.scope-test
   'bb-mcp.start-script-test])
