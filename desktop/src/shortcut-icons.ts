// Ícones dos atalhos: os mesmos desenhos do Android (shortcutIcon em ShortcutsPanel.kt, Material Outlined),
// redesenhados no traço da família do desktop (24×24, traço arredondado). Sem DOM: o teste confere que
// todo atalho do catálogo tem o seu.

export const SHORTCUT_ICONS: Record<string, string> = {
  // ContentPasteGo: prancheta com a seta saindo.
  paste: 'M9 3.5h6v3H9zM15 5h2a1.5 1.5 0 0 1 1.5 1.5V11M9 5H7a1.5 1.5 0 0 0-1.5 1.5v12A1.5 1.5 0 0 0 7 20h5M14 16.5h7M18.5 14l2.5 2.5-2.5 2.5',
  // ContentPaste: prancheta.
  clipboard: 'M9 3.5h6v3H9zM15 5h2a1.5 1.5 0 0 1 1.5 1.5v12A1.5 1.5 0 0 1 17 20H7a1.5 1.5 0 0 1-1.5-1.5v-12A1.5 1.5 0 0 1 7 5h2M9 11h6M9 14.5h4',
  // ScreenShare: computador com a seta subindo na tela.
  sendclip: 'M5.5 5h13A1.5 1.5 0 0 1 20 6.5V16H4V6.5A1.5 1.5 0 0 1 5.5 5zM2.5 19h19M12 13.5V8M9.5 10.5 12 8l2.5 2.5',
  rewrite: 'm4 16 10-10 4 4L8 20l-5 1zM12 8l4 4M17 3l1-2 1 2 2 1-2 1-1 2-1-2-2-1z',
  // Search: lupa.
  search: 'M10.5 17.5a7 7 0 1 0 0-14 7 7 0 0 0 0 14zM15.5 15.5 20.5 20.5',
  // ContentCopy.
  copy: 'M9 8.5h9.5A1.5 1.5 0 0 1 20 10v9.5a1.5 1.5 0 0 1-1.5 1.5H9a1.5 1.5 0 0 1-1.5-1.5V10A1.5 1.5 0 0 1 9 8.5zM16 8.5V5a1.5 1.5 0 0 0-1.5-1.5H5A1.5 1.5 0 0 0 3.5 5v9.5A1.5 1.5 0 0 0 5 16h2.5',
  // ContentCut: tesoura.
  cut: 'M6.5 20.5a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5zM17.5 20.5a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5zM8.3 16.2 18 3.5M15.7 16.2 6 3.5',
  // SelectAll: quadrado tracejado com outro dentro.
  selectAll: 'M4 7V5.5A1.5 1.5 0 0 1 5.5 4H7M17 4h1.5A1.5 1.5 0 0 1 20 5.5V7M20 17v1.5a1.5 1.5 0 0 1-1.5 1.5H17M7 20H5.5A1.5 1.5 0 0 1 4 18.5V17M10.5 4h3M10.5 20h3M4 10.5v3M20 10.5v3M8.5 8.5h7v7h-7z',
  // Undo / Redo.
  undo: 'M8.5 14 4 9.5 8.5 5M4 9.5h10.5a5.5 5.5 0 0 1 0 11H11',
  redo: 'M15.5 14 20 9.5 15.5 5M20 9.5H9.5a5.5 5.5 0 0 0 0 11H13',
  // OpenWith: quatro setas.
  cursor: 'M12 3v18M3 12h18M9.5 5.5 12 3l2.5 2.5M9.5 18.5 12 21l2.5-2.5M5.5 9.5 3 12l2.5 2.5M18.5 9.5 21 12l-2.5 2.5',
  // PhotoCamera.
  camera: 'M4.5 7.5h3L9 5h6l1.5 2.5h3A1.5 1.5 0 0 1 21 9v9a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 18V9a1.5 1.5 0 0 1 1.5-1.5zM12 16.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7z',
  // PhotoLibrary: pilha de fotos com a montanha.
  gallery: 'M8 3.5h11A1.5 1.5 0 0 1 20.5 5v11a1.5 1.5 0 0 1-1.5 1.5H8A1.5 1.5 0 0 1 6.5 16V5A1.5 1.5 0 0 1 8 3.5zM3.5 7v12A1.5 1.5 0 0 0 5 20.5h12M9.5 14.5l2.8-3.3 2.2 2.3 1.5-1.5 2 2.5M15.5 7.5h.01',
  // DocumentScanner: cantos do visor e linhas de texto.
  scanText: 'M4 8V5.5A1.5 1.5 0 0 1 5.5 4H8M16 4h2.5A1.5 1.5 0 0 1 20 5.5V8M20 16v2.5a1.5 1.5 0 0 1-1.5 1.5H16M8 20H5.5A1.5 1.5 0 0 1 4 18.5V16M8 9h8M8 12h8M8 15h5',
  // QrCodeScanner: cantos do visor e o código.
  scanQr: 'M4 8V5.5A1.5 1.5 0 0 1 5.5 4H8M16 4h2.5A1.5 1.5 0 0 1 20 5.5V8M20 16v2.5a1.5 1.5 0 0 1-1.5 1.5H16M8 20H5.5A1.5 1.5 0 0 1 4 18.5V16M8 8h3v3H8zM13 8h3v3h-3zM8 13h3v3H8zM13.5 13.5h.01M16 16h.01M16 13.5h.01M13.5 16h.01',
  // Mic (contorno).
  dictation: 'M12 14.5a3 3 0 0 0 3-3V6a3 3 0 1 0-6 0v5.5a3 3 0 0 0 3 3zM18 11.5a6 6 0 0 1-12 0M12 17.5V21M9 21h6',
  // EmojiEmotions.
  emoji: 'M12 20.5a8.5 8.5 0 1 0 0-17 8.5 8.5 0 0 0 0 17zM8.6 14.3c.8 1.3 2 2 3.4 2s2.6-.7 3.4-2M9.2 9.8h.01M14.8 9.8h.01',
  // Interests: círculo, triângulo, quadrado e cruz.
  stickers: 'M7.5 10.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM16.5 3.5l4 7h-8zM4 14h6.5v6.5H4zM17 13.5v7.5M13.25 17.25h7.5',
  // Key.
  bitwarden: 'M8 15.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM11.5 12H21M18 12v3M15 12v2.5',
  // Language: globo.
  switchKeyboard: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18zM3 12h18M12 3c2.4 2.5 3.6 5.5 3.6 9s-1.2 6.5-3.6 9c-2.4-2.5-3.6-5.5-3.6-9S9.6 5.5 12 3z',
  // Settings: engrenagem (a mesma da barra da prévia).
  settings: 'M12 15.2a3.2 3.2 0 1 0 0-6.4 3.2 3.2 0 0 0 0 6.4zM19.4 13.5l1.6 1.2-1.8 3.1-1.9-.7a7 7 0 0 1-1.8 1l-.3 2H10.8l-.3-2a7 7 0 0 1-1.8-1l-1.9.7L5 14.7l1.6-1.2a7 7 0 0 1 0-3L5 9.3l1.8-3.1 1.9.7a7 7 0 0 1 1.8-1l.3-2h3.4l.3 2a7 7 0 0 1 1.8 1l1.9-.7 1.8 3.1-1.6 1.2a7 7 0 0 1 0 3z',
};

/** Ícones da tela (não são atalhos): grade (▦ do teclado), alfinete, alça de arrastar, setas, microfone cheio. */
export const UI_ICONS = {
  grid: 'M5.5 4h3.5A1.5 1.5 0 0 1 10.5 5.5V9A1.5 1.5 0 0 1 9 10.5H5.5A1.5 1.5 0 0 1 4 9V5.5A1.5 1.5 0 0 1 5.5 4zM15 4h3.5A1.5 1.5 0 0 1 20 5.5V9a1.5 1.5 0 0 1-1.5 1.5H15A1.5 1.5 0 0 1 13.5 9V5.5A1.5 1.5 0 0 1 15 4zM5.5 13.5H9a1.5 1.5 0 0 1 1.5 1.5v3.5A1.5 1.5 0 0 1 9 20H5.5A1.5 1.5 0 0 1 4 18.5V15a1.5 1.5 0 0 1 1.5-1.5zM15 13.5h3.5A1.5 1.5 0 0 1 20 15v3.5a1.5 1.5 0 0 1-1.5 1.5H15a1.5 1.5 0 0 1-1.5-1.5V15a1.5 1.5 0 0 1 1.5-1.5z',
  /** PushPin: a cabeça (pode ser cheia) e a agulha, em dois traços. */
  pinHead: 'M8.5 3.5h7M9.75 3.5v5.25L6.5 12.5v1.5h11v-1.5l-3.25-3.75V3.5z',
  pinNeedle: 'M12 14v6.5',
  drag: 'M5 9.5h14M5 14.5h14',
  up: 'M12 19V5.5M6.5 11 12 5.5l5.5 5.5',
  down: 'M12 5v13.5M6.5 13l5.5 5.5 5.5-5.5',
  mic: 'M12 14.5a3 3 0 0 0 3-3V6a3 3 0 1 0-6 0v5.5a3 3 0 0 0 3 3zm5.3-3a.8.8 0 0 1 1.6 0 6.9 6.9 0 0 1-6.1 6.8V20h2.4a.8.8 0 0 1 0 1.6H9.8a.8.8 0 0 1 0-1.6h2.4v-1.7a6.9 6.9 0 0 1-6.1-6.8.8.8 0 0 1 1.6 0 5.3 5.3 0 0 0 10.6 0z',
} as const;
