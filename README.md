# Squeeze

Compresses videos and photos on Android 13 and later. No internet permission.

## Install
1. Download `Squeeze-1.0.apk` on the phone and open it.
2. Allow installs from that app if asked. If Play Protect warns, choose to install anyway.
3. On first launch, choose **Allow all** for photos and videos, and allow location and notifications.

## Build
Push to the `app` branch. The "Build APK" workflow builds an unsigned APK and puts it on the
`apk-build` branch. Sign it with your own key:

    zipalign -f -p 4 app-release-unsigned.apk aligned.apk
    apksigner sign --ks squeeze.jks --out Squeeze.apk aligned.apk

Updates only install over an older copy when signed with the same key.

## Test checklist (use copies, with Delete originals OFF until 1-7 pass)
| # | Test | Expected | Result |
|---|------|----------|--------|
| 1 | 1080p video | Smaller file in Squeeze album; plays; sound in sync; same date and location | |
| 2 | 4K video | Same resolution and frame rate; smaller | |
| 3 | Portrait video | Upright, not stretched | |
| 4 | Photo, HEIC and JPEG | Upright, sharp, date and location kept | |
| 5 | Mixed queue of 5+, gallery and system picker | One at a time, per-item and overall progress | |
| 6 | Cancel a running video, remove a waiting one | No output for cancelled item; originals present | |
| 7 | Screen off during a long queue | Finishes; notification shown | |
| 8 | Low storage (nearly fill the phone) | "Not enough free storage"; originals present | |
| 9 | Delete ON, decline the prompt | All originals kept, not asked again | |
| 10 | Delete ON, accept | One prompt per batch; only verified, smaller items deleted | |
| 11 | HDR photos, slow-motion and motion photo files | "Skipped" with a reason; original untouched | |
| 12 | HDR video, "Compress anyway" | Labelled HDR; copy still looks HDR; original kept | |
| 13 | A failed or cancelled item, "Try again" | Runs again | |
| 14 | Date and time of a compressed video | Same as the original in the gallery | |
| 15 | Add a Squeeze copy, then an original compressed before | "Made by Squeeze" / "Compressed before"; skipped unless you tap "Compress anyway" | |

## Limits
- "Browse by size" opens the Android Files picker. In it, open Videos or Images, then a folder, then Sort by size.
- Photos above 40 MP are written tile by tile. If no HEIC passes the picture comparison, JPEG is used.
- Files that are already Squeeze copies, or have "squeezed" in the name, are not compressed again.
- HDR videos are skipped unless you tap "Compress anyway". HDR10 and HLG are kept as HDR; if that fails,
  "Convert to SDR" is offered. HDR originals are never deleted. HDR10+ and Dolby Vision extra data may be lost.
- HDR photos, 10-bit SDR video, slow motion, motion photos, RAW and animated files are skipped.
  Detection relies on file markers and has not been tested against OnePlus camera files.
- Photos are converted to sRGB. Camera maker notes and XMP data are not copied.
- If HEVC fails, H.264 is used and the item says so.
- The media library adds ACCESS_NETWORK_STATE (network status only, not internet access).

## Tested
- Real phone (CPH2569, Android 15): the owner reported video compression in earlier versions working well.
- Build machine: the app compiles; bitrate, matching, MP4 date, picture comparison and colour
  conversion checks pass; signature verifies.
- Not tested on a device: the new photo encoder and photo checks, the Delete originals button.
