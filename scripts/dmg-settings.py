# dmgbuild settings for the synq .dmg (used by scripts/make-dmg.sh, which passes -D app=… -D bg=…).
# Icon positions match art/dmg-background.py.
import os
app = defines["app"]
files = [app]
symlinks = {"Applications": "/Applications"}
background = defines["bg"]
window_rect = ((200, 120), (600, 380))
default_view = "icon-view"
show_toolbar = False
show_sidebar = False
show_status_bar = False
show_pathbar = False
icon_size = 112
text_size = 13
icon_locations = {os.path.basename(app): (160, 170), "Applications": (440, 170)}
format = defines.get("format", "UDZO")
filesystem = "HFS+"
