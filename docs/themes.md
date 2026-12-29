# Your own theme

Settings → Appearance → **Your own theme**. Pick a ready-made one or start from the usual look:
tap what you want to change in the preview, and the panel below it shows its colours, size,
corners and font. **Reset** takes it back to the usual. **Save** puts the theme to use;
**Standard theme** drops it all at once, with an undo.

**Every vault can look different.** With a vault open the page changes that vault's theme only;
it is kept inside the vault, encrypted, and comes along when the container is synced or restored.
Opened from the unlock screen, it changes the theme of that screen, which vaults without a theme
of their own wear too. The menu can give a vault's theme to the unlock screen as well, or remove
it from the vault.

**Fonts.** Font → *Add a font* takes a `.ttf` or `.otf` file of up to 8 MB. A vault keeps its
fonts inside, up to 16 of them, and draws with them straight from memory; that needs Android 10.
A font of the unlock screen works on any version. Bold and italic are made from the one file.

Dark mode can have colours of its own: turn that on in the menu, then the sun or the moon on the
preview picks the side to change.

The `</>` button shows the same theme as CSS, and the rest of this page is about that. Both ways
change one text: what you write stays when you go back to picking colours, comments included.
A `.css` file can be opened and saved from the menu.

That page always keeps the app's usual colours, so a theme gone wrong can be repaired there.

```css
:root {
  --background: #f6efe0;
  --text: #3b2f24;
  --accent: #a4501f;
  --radius: 8px;
}

h1, h2 { color: var(--accent); }
.note { font-size: 19px; line-height: 1.7; }
.card { border: none; background: #efe5d0; }

@media (prefers-color-scheme: dark) {
  :root { --background: #241d16; --text: #e6d8c0; --accent: #e0935a; }
  .card { background: #2e261d; }
}
```

## Colours and shape: `:root`

Any of them can be left out: the app works out the rest from the background, the text and the
accent.

| Variable | What it colours |
|---|---|
| `--background`, `--text` | everything's background and text; also `background` and `color` |
| `--accent` | buttons, links, selected things; also `accent-color` |
| `--accent-text` | text on a button |
| `--accent-soft` | the plus button, the selected section, picked cards |
| `--second` | tags, strings in code |
| `--muted` | dimmer text, icons |
| `--surface`, `--surface-high` | panels; fields and dialogs |
| `--border`, `--error` | outlines; warnings and deleting |
| `--radius` | how round corners are: `16px` as usual, `0` square; also `border-radius` |
| `--font` | `serif`, `sans-serif`, `monospace`, `cursive` or a font you added, by its name: `"Lora", serif`; also `font-family` |

Variables of your own work too: `--mine: #aa0000`, then `var(--mine)`.

## Parts of the app

| Selector | What it is | Properties |
|---|---|---|
| `.note` | the text of an entry | `color`, `background`, `font-family`, `font-size`, `line-height` |
| `.title` | its title | `color`, `font-family`, `font-size`, `font-weight`, `font-style` |
| `h1`, `h2`, `h3` | headings | the same |
| `a` | links | `color`, `text-decoration` |
| `strong`, `em` | bold, italic | `color` |
| `code` | code | `color`, `background`, `border-radius` |
| `blockquote` | quotes and the line beside them | `color`, `border`, `font-style` |
| `.card`, `.folder` | an entry and a folder in the lists | `color`, `background`, `border`, `border-radius` |
| `.tag`, `button`, `input` | tags, main buttons, fields and search | the same |

A card with a colour of its own keeps it.

## What is different from a browser

- Colours: `#rgb`, `#rrggbb`, with alpha, `rgb()`, `hsl()` and the CSS names. Sizes: `px`,
  `em`, `pt` or a bare number.
- The later rule wins. There are no nested selectors, classes of your own, `calc()`,
  animations or pictures. `url()` and `@import` are not supported at all: a theme loads
  nothing.
- What the app does not understand is skipped and named with its line; the rest works.
- Text that could not be told from its background gets another colour, so a theme cannot lock
  you out.

The theme of the unlock screen and its fonts are stored unencrypted, like the rest of the app's
settings. Keep anything private out of its comments. A theme file saved from the menu holds the
CSS only, not the fonts.
