(ns waymark10.test.mcp-tools
  "The MCP surface's fixed tool names, which the mcp pack of
  waymark10.test.packs proves `tools/list` serves to every caller.
  Split out of packs (ticket e52f6cd8) to keep that namespace under its
  size.")

(def mcp-tool-names
  #{"waymark_discover" "waymark_schema" "waymark_query"
    "waymark_get" "waymark_invoke" "waymark_history"
    ;; the seventh fixed tool (waymark-pywy.3): generic, still no
    ;; route of its own
    "waymark_resolve"
    ;; the in-flight and held reads (tickets 524a4705, 14cbd2f4)
    "waymark_in_flight" "waymark_held" "waymark_inbox"
    ;; the sitter's checkpoint (ticket e52f6cd8): what it is doing,
    ;; what it found and what comes next, written on its sitting
    "waymark_checkpoint"
    ;; the eighth fixed tool (spec-seat.md R-12.14): how ONE session of
    ;; a person's connector becomes a seat's sitter, by the key in its
    ;; instructions — fixed for every caller, because a list that only
    ;; showed it to a keyed session would leak which seats exist
    "waymark_sit"
    ;; the two power tools (waymark-912p): the Gate door's MCP
    ;; surface, fixed for every caller — what a grant admits is read
    ;; through waymark_powers, never appended to this list
    "waymark_powers" "waymark_power"
    ;; the pursuit tool (GRAIL 3/3): a goal reached through ordinary
    ;; invokes under the caller's own grant — fixed for every caller
    "waymark_pursue"})
