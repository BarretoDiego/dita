#!/usr/bin/env bash
# Gera as amostras das fontes do catálogo (res/font/sample_<id>.ttf): só os glifos do nome de cada
# fonte, no peso 600 (o do título da lista), para a lista de fontes mostrar cada nome na própria letra antes do download.
# Mesmos arquivos, commit e SHA-256 de KeyFonts.kt. Precisa de curl e uv (roda o fonttools com uvx).
set -euo pipefail
cd "$(dirname "$0")/.."
COMMIT=06bfe0d62a98375cb09c942fa18e68bd32cff057
OUT=app/src/main/res/font
TMP=$(mktemp -d)
FT="uvx --from fonttools==4.60.1"
trap 'rm -rf "$TMP"' EXIT

# id|nome|arquivo no google/fonts|sha256
while IFS='|' read -r id name path sha; do
  [ -z "$id" ] && continue
  curl -fsSL "https://raw.githubusercontent.com/google/fonts/$COMMIT/$path" -o "$TMP/$id.ttf"
  echo "$sha  $TMP/$id.ttf" | shasum -a 256 -c - >/dev/null
  # Fonte variável: fixa o peso 600 (e os outros eixos no padrão) antes de recortar.
  $FT fonttools varLib.instancer "$TMP/$id.ttf" wght=600 -o "$TMP/$id-600.ttf" -q 2>/dev/null || cp "$TMP/$id.ttf" "$TMP/$id-600.ttf"
  $FT fonttools varLib.instancer "$TMP/$id-600.ttf" -o "$TMP/$id-static.ttf" -q --static 2>/dev/null || cp "$TMP/$id-600.ttf" "$TMP/$id-static.ttf"
  $FT pyftsubset "$TMP/$id-static.ttf" --text="$name" --layout-features='kern,liga' \
    --no-hinting --desubroutinize --name-IDs='1,2,4,6' --output-file="$OUT/sample_$id.ttf"
  printf '%-10s %6d bytes\n' "$id" "$(wc -c < "$OUT/sample_$id.ttf")"
done <<'LIST'
atkinson|Atkinson Hyperlegible|ofl/atkinsonhyperlegiblenext/AtkinsonHyperlegibleNext%5Bwght%5D.ttf|5a455d1cfa099b601ab70751bb9673e8fe1854dc4500c80e1a220d0d75e31745
inter|Inter|ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf|29160a80ff49ddcab2c97711247e08b1fab27a484a329ce8b813d820dc559031
lexend|Lexend|ofl/lexend/Lexend%5Bwght%5D.ttf|3add53e641fbc81da64da4bb254285e2831b52b029527bc0714e2b9610832ee6
nunito|Nunito|ofl/nunito/Nunito%5Bwght%5D.ttf|bb55a5ca5c2042335b3991af27c4d0705d0ef41cac6164ac737fd8f2a1e85207
jetbrains|JetBrains Mono|ofl/jetbrainsmono/JetBrainsMono%5Bwght%5D.ttf|48715a42ec242c21e9f02692891e147d022299a52e48d5e413e1a942193ffeda
fraunces|Fraunces|ofl/fraunces/Fraunces%5BSOFT%2CWONK%2Copsz%2Cwght%5D.ttf|177ff6c0f14e5550a3c624247cd1189611d4eb65d000b14944c63d967958abbb
LIST
