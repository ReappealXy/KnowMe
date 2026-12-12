param(
    [Parameter(Mandatory = $false)]
    [ValidateRange(1, 5)]
    [int]$Icon = 1,
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"
$WinDir = $PSScriptRoot
$Slugs = @(
    "01-xiaohei-timekeeper",
    "02-xiaohei-observer",
    "03-obsidian-emerald-prism",
    "04-cyber-chrono-orb",
    "05-jade-sundial-compass"
)
$Selected = $Slugs[$Icon - 1]

python -c "
import shutil
from pathlib import Path
from PIL import Image, ImageDraw, ImageFilter

win_dir = Path(r'$WinDir')
cand_dir = win_dir / 'icon_candidates'
assets_dir = win_dir / 'assets'
assets_dir.mkdir(parents=True, exist_ok=True)
slug = '$Selected'

shutil.copy2(cand_dir / f'{slug}.ico', assets_dir / 'app_icon.ico')
Image.open(cand_dir / f'{slug}.png').convert('RGBA').resize((256, 256), Image.Resampling.LANCZOS).save(assets_dir / 'app_icon.png', format='PNG')

W, H = 328, 628
banner = Image.new('RGBA', (W, H), (255, 255, 255, 255))
aura = Image.new('RGBA', (W, H), (0, 0, 0, 0))
ImageDraw.Draw(aura).ellipse((34, 130, 294, 390), fill=(16, 185, 129, 24))
aura = aura.filter(ImageFilter.GaussianBlur(30))
banner.alpha_composite(aura)
ico_lg = Image.open(cand_dir / f'{slug}.png').convert('RGBA').resize((236, 236), Image.Resampling.LANCZOS)
mask = Image.new('L', (236, 236), 0)
ImageDraw.Draw(mask).rounded_rectangle((0, 0, 235, 235), radius=52, fill=255)
banner.paste(ico_lg, ((W - 236)//2, 140), mask)
ImageDraw.Draw(banner).line([(W - 1, 24), (W - 1, H - 24)], fill=(226, 232, 240, 255), width=1)
banner.convert('RGB').save(assets_dir / 'wizard_banner.bmp', format='BMP')

sm = Image.new('RGBA', (110, 110), (255, 255, 255, 255))
ico_sm = Image.open(cand_dir / f'{slug}.png').convert('RGBA').resize((104, 104), Image.Resampling.LANCZOS)
sm_mask = Image.new('L', (104, 104), 0)
ImageDraw.Draw(sm_mask).rounded_rectangle((0, 0, 103, 103), radius=24, fill=255)
sm.paste(ico_sm, (3, 3), sm_mask)
sm.convert('RGB').save(assets_dir / 'wizard_small.bmp', format='BMP')
"

Write-Host "Switched active desktop & installer icon to #$Icon ($Selected)" -ForegroundColor Green
if ($Rebuild) {
    & "$WinDir\build_exe.ps1"
}
