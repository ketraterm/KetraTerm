# Terminal features

These capabilities belong to the shared terminal pipeline and are available to
headless and Swing hosts. Host actions and replies remain subject to session policy.

## Screen and text

| Feature | Support |
| --- | --- |
| Cursor movement | Absolute/relative positioning, including [relative cursor aliases](../reference/protocol.md#relative-cursor-aliases), origin mode, DEC and ANSI/SCO save/restore, and configurable forward/backward tab stops. |
| Scrolling and margins | Vertical and horizontal regions, forward/reverse scrolling, line insertion/deletion. DECOM reset permits page addressing outside margins; DECOM set uses margin-relative addressing. See the [core cursor contract](../../ketraterm-core/docs/terminal-core-contract.md#cursor-contract). |
| Cell editing | Character and column insertion/deletion, erase, protected cells, and selective erase. |
| Writing modes | Insert/replace, autowrap, and automatic newline modes. |
| Repeat character | REP (`CSI Ps b`) repeats the preceding retained grapheme with the current pen and ordinary write semantics, subject to a per-command resource limit. See the [protocol contract](../reference/protocol.md#repeat-character). |
| Reverse wrap | Modes 45/1045 apply to BS and CUB with autowrap enabled: soft-wrapped rows only (45), or hard breaks and top-to-bottom margin cycling (1045). |
| Rectangular operations | Erase, selective erase, fill, copy, attribute changes/reversal, and base VT420 checksum. Copy/checksum use the active page only. |
| Alternate screen | Modes 47/1047/1049, screen-local saved cursor state, and primary scrollback preservation. |
| Scrollback | Bounded history, incremental storage allocation, and logical-line resize reflow. |
| Grid width | Minimum two columns, with 80/132-column switching through DECCOLM. |
| Resets | Hard reset, soft reset, screen/history erase, Kitty ED 22 [screen-to-history clear](../reference/protocol.md#screen-to-history-clear), and DEC alignment test. |
| Synchronized output | Mode 2026 delays frame publication until completion or timeout. |
| Character sets | ASCII and DEC Special Graphics, G0–G3 designation, locking and single shifts. |
| Unicode | UTF-8 decoding, grapheme segmentation using Unicode 17 property tables, combining marks, wide characters, and emoji sequences. See [segmentation coverage](../../ketraterm-parser/docs/grapheme-segmentation.md#2-grapheme-segmentation-unicode-uax-29). Mode 2027 reports grapheme processing as permanently enabled; see [mode status](../reference/protocol.md#mode-status-reports). |
| Stream handling | Incremental decoding across byte chunks, malformed UTF-8 recovery, and bounded CSI/OSC/DCS collection with cancellation and overflow recovery. |
| Width policy | Pinned Unicode width tables, configurable ambiguous width, and base-specific VS15/VS16 cell allocation; unsupported presentation bases retain their ordinary width. See the [core contract](../../ketraterm-core/docs/terminal-core-contract.md#unicode-scalar-and-width-policy). |

Streaming graphemes retain up to 32 codepoints; direct core cluster writes reject
longer prefixes before mutation. Later width changes update the
published cell without undoing committed wraps, scrolling, or overwrites, so
placement can depend on input chunk boundaries. See the
[streaming contract](../reference/protocol.md#streaming-grapheme-placement).

## Appearance

| Feature | Support |
| --- | --- |
| Colors | ANSI/bright colors, 256-color palette, 24-bit RGB, and underline colors. |
| Text attributes | Bold, faint, italic, blink, inverse, conceal, strikethrough, and overline. |
| Reverse video | Screen-wide reverse-video mode, independent of per-cell inverse attributes. |
| Underlines | Single, double, curly, dotted, and dashed. |
| Cursor | Block, underline, and bar shapes; visibility and blinking controls. |
| Dynamic colors | OSC 4/10/11/12 palette and foreground/background/cursor changes and queries; OSC 104 and 110/111/112 restore configured theme colors. |
| Kitty colors | OSC 21 ordered set/reset/query batches for indexed, foreground/background, cursor, and selection colors; dynamic cursor/selection colors. [Protocol details](../reference/protocol.md#kitty-colors). |
| Color stack | Kitty OSC 30001/30101 save and restore effective colors and dynamic behavior in a bounded stack. [Protocol details](../reference/protocol.md#color-stack). |
| Hyperlinks | OSC 8 links with bounded retention. |
| Mouse pointer | OSC 22 set/reset for 14 portable CSS shapes; [protocol details](../reference/protocol.md#pointer-shapes). |

## Keyboard, mouse, and paste

| Feature | Support |
| --- | --- |
| Keyboard | Cursor/function/keypad keys, modifiers, application modes, Backarrow mode, and committed text. |
| xterm key resources | modifyOtherKeys and independent modifier/format resources with status queries. |
| Win32 keyboard | ConPTY private mode 9001 enables Windows records for printable keys, navigation and editing keys, F1–F24, keypad keys, and supported modifiers. See the [input contract](../../ketraterm-input/docs/terminal-input-contract.md#mode-state-contract) for precedence and metadata limits. |
| Kitty keyboard | Progressive flag negotiation and encoding, with screen-local stacks that restore set baselines; available flags depend on host input metadata. [Stack contract](../../ketraterm-core/docs/terminal-core-contract.md#mode-state-contract). |
| Paste | Bracketed paste, control-character protection, and configurable newline handling. |
| Mouse tracking | X10, normal, button-event, and any-event tracking. |
| Mouse behavior | Mode 1007 controls alternate-screen wheel-to-cursor-key input; XTSHIFTESCAPE (`CSI > Ps s`) requests Shift mouse capture. Hosts retain control over reporting and wheel translation. |
| Mouse encoding | Legacy, UTF-8, SGR, URXVT, and SGR pixel coordinates. |
| Focus | Mode-controlled focus-in/focus-out reports. |

Portable Swing hosts advertise conservative Kitty flags; native layout, IME,
and complete key-lifecycle support remain [open work](../terminal-feature-gap-map.md#input).
The [input contract](../../ketraterm-input/docs/terminal-input-contract.md)
defines event and encoding behavior.

## Host integration and queries

| Feature | Support |
| --- | --- |
| Titles | Window/icon titles and title stack operations. |
| Shell metadata | OSC 7 directories and OSC 133 prompt/command markers; see [shell support](shells.md). |
| Clipboard | Selection-aware OSC 52 host callbacks and iTerm2 OSC 1337 Copy for general clipboard text writes. Built-in desktop providers write to the clipboard and read from the clipboard or available primary selection. |
| MIME clipboard | Kitty OSC 5522 reads, type listing and multipart writes with MIME aliases. Kitty mode 5522 reports explicit Paste actions and grants one read of the offered snapshot. Embedded hosts supply a clipboard provider. Standalone uses the native clipboard and available primary selection. [Protocol and limits](../reference/protocol.md#kitty-mime-clipboard). |
| Notifications | OSC 9 and OSC 777, including optional severity; [protocol](../reference/notifications.md). |
| Progress reports | OSC 9;4 normal, error, indeterminate, warning and hidden states, with retained session observation; [contract](../reference/protocol.md#progress-reporting). |
| Program status | OSC 7501 capability discovery and bounded per-session records for idle, working, blocked, done, and error states. [Protocol and lifetime](../reference/protocol.md#program-status). |
| Program resume | OSC 7577 authenticated resume reports for opted-in local PTYs. [Protocol and lifetime](../reference/protocol.md#program-resume). |
| Bell | BEL events and retained urgency/pop-on-bell modes for host handling. |
| Window actions | Minimize, restore, move, raise/lower, resize, and maximize requests where the host permits them. |
| Status queries | Operating status, cursor position, primary/secondary device attributes, [XTVERSION product/build identity](../reference/protocol.md#xtversion), and supported mode status. |
| Capability queries | DECRQSS and [XTGETTCAP](../reference/protocol.md#xtgettcap) through explicit allowlists. XTGETTCAP discovers identity, colors, scrolling, paste delimiters, underline styles/colors and common legacy keyboard names/aliases, including Shift+Home/Left/Right/End and application-keypad corners, with per-capability replies. Keyboard answers follow current modes, modifier levels and host Backspace policy. |
| Window reports | Minimized state, text-area and character-cell pixel dimensions (`CSI 14 t` / `CSI 16 t`), grid dimensions, and screen-size reports. Pixel dimensions require host data; the current screen-size reply uses the terminal grid. |
| Color scheme | One-shot light/dark query and mode 2031 subscriptions to host theme changes, including palette changes within the same light/dark preference. |
| In-band resize | Mode 2048 reports text-area rows, columns, and pixel dimensions on enable and after size changes; unavailable pixel dimensions are zero. |
| Glyph Protocol | Negotiates monochrome `glyf` registration for the session, queries and clears the glossary, and renders registered codepoints in the text foreground in Swing. [Wire and embedding contract](../reference/protocol.md#glyph-protocol). |
| Kitty graphics | Inline RGB/RGBA and PNG, bounded zlib/chunked uploads, queries, ordinary cropped/scaled placements, deletion, screen lifecycle and Swing rendering. Session decoding preserves stream order while frame reads and ordinary input remain available; bounded raster reuse covers scrolling out of view and back. [Real application verification](../../tools/kitty-graphics/README.md#real-application-smoke-tests). [Windows backend caveats](../../ketraterm-pty/docs/pty4j-backend-limitations.md#windows-graphics-cursor-desynchronization). [Remaining extensions](../terminal-feature-gap-map.md#optional-protocol-work). |
| Custom OSC | Ordered callbacks for unsupported numeric OSC commands. |
| Host policy | Independent controls for clipboard, titles, links, notifications, window actions, colors, and terminal replies. |

Clipboard access is denied by default in the library. Fresh product settings
allow clipboard writes and ask before reads. Payload limits and permission
checks apply to all output in a session, including remote programs.

See the [protocol reference](../reference/protocol.md) for collection
limits and query allowlists, and the [gap map](../terminal-feature-gap-map.md)
for unsupported protocols.
