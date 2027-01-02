#!/usr/bin/env bash
# Makes the test clips in app/src/androidTest/assets/fixtures. The clips are committed, so
# only run this to change them. It needs FFmpeg with libx264, libx265, libaom and LAME (made with 6.1.1).
# The app, the build and CI never use FFmpeg.
#
# Every frame shows its own number, on a grid of 8 columns and 5 rows:
#   row 0, row 4   corners: red, green (top), blue, yellow (bottom). The rest is grey
#   row 1          the number in binary, highest bit on the left. White is 1
#   row 3          the same bits inverted, so a damaged picture cannot pass
#   row 2          grey
# <clip>.txt lists the time of every frame in microseconds, as FFmpeg sees it.
set -euo pipefail
cd "$(dirname "$0")/.."

out=app/src/androidTest/assets/fixtures
limit_kb=300
rm -rf "$out"
mkdir -p "$out"

col='floor(X*8/W)'
row='floor(Y*5/H)'
bit="mod(floor(N/pow(2,7-$col)),2)"
# channel <top left> <top right> <bottom left> <bottom right>: one colour channel, 0 to 255
channel() {
  local corners="if(lt($row,2),if(lt($col,4),$1,$2),if(lt($col,4),$3,$4))"
  local edge="if(eq($col,0)+eq($col,7),$corners,128)"
  echo "if(eq($row,1),235*$bit,if(eq($row,3),235*(1-$bit),if(eq($row,2),128,$edge)))"
}
picture="format=gbrp,geq=r='$(channel 220 20 20 220)':g='$(channel 20 200 20 200)':b='$(channel 20 20 220 20)'"

sdr=(-pix_fmt yuv420p -color_range tv -colorspace bt709 -color_primaries bt709 -color_trc bt709)
to709=scale=out_color_matrix=bt709:out_range=tv
exact=(-fflags +bitexact -flags:v +bitexact -flags:a +bitexact -map_metadata -1 -threads 1)

# clip <name> <size> <rate> <frames> <more filters or null> <x264 options> [more output options]
clip() {
  local name=$1 size=$2 rate=$3 frames=$4 filters=$5 x264=$6
  shift 6
  ffmpeg -v error -y -f lavfi -i "color=size=$size:rate=$rate" -frames:v "$frames" \
    -vf "$picture,$filters,$to709" -c:v libx264 -preset veryslow -crf 30 -x264-params "$x264" \
    "${sdr[@]}" "${exact[@]}" "$@" "$out/$name.mp4"
}

# 1. Constant frame rate, no B-frames, a keyframe every 30 frames.
clip cfr 320x180 30 90 null bframes=0:keyint=30:scenecut=0
# 2. B-frames that other B-frames depend on, at 29.97 fps. Files store these out of order.
clip bframes 320x180 30000/1001 90 null bframes=3:b-adapt=0:b-pyramid=normal:keyint=30:scenecut=0
# 3. Open GOP: the B-frames before a keyframe need the group before it.
clip opengop 320x180 30 90 null bframes=3:b-adapt=0:open-gop=1:keyint=30:scenecut=0
# The same in HEVC, where open groups are common because x265 makes them by default.
ffmpeg -v error -y -f lavfi -i color=size=320x180:rate=30 -frames:v 90 -vf "$picture,null,$to709" \
  -c:v libx265 -preset slow -crf 30 -tag:v hvc1 "${sdr[@]}" "${exact[@]}" \
  -x265-params "log-level=error:pools=1:frame-threads=1:info=0:bframes=3:b-adapt=0:open-gop=1:keyint=30:min-keyint=30:scenecut=0" \
  "$out/opengop-hevc.mp4"
# 4. Variable frame rate with B-frames: times wander by up to 12 ms, there is half a second
#    without a frame, and a stretch at double speed.
vfr="settb=1/90000,setpts='90*floor(if(lt(N,60),N*33.3,1998+(N-60)*16.7)+if(lt(N,60),12,5)*sin(N*1.7)+if(gte(N,30),500,0))'"
clip vfr 320x180 30 90 "$vfr" bframes=2:b-adapt=0:keyint=40:scenecut=0 \
  -fps_mode passthrough -enc_time_base 1/90000 -video_track_timescale 90000

# 5. Phones store portrait video on its side with a rotation tag. These are upright when shown.
#    -display_rotation counts anticlockwise, Android's rotation counts clockwise.
rotated() {
  local degrees=$1 size=$2 turn=$3
  clip upright "$size" 30 10 "$turn" bframes=0:keyint=10
  ffmpeg -v error -y -display_rotation "-$degrees" -i "$out/upright.mp4" -c copy "${exact[@]}" "$out/rot$degrees.mp4"
  rm "$out/upright.mp4"
}
rotated 90 180x320 transpose=cclock
rotated 180 320x180 hflip,vflip
rotated 270 180x320 transpose=clock

# 6. Sound that starts after or before the picture. The pitch rises on the left and falls on
#    the right, so every moment sounds different.
sound() {
  local name=$1 rate=$2 delay_video=$3 delay_audio=$4
  local up='0.4*sin(2*PI*(200*t+600*t*t))' down='0.4*sin(2*PI*(4000*t-500*t*t))'
  clip silent 320x180 30 60 null bframes=0:keyint=30:scenecut=0
  ffmpeg -v error -y -itsoffset "$delay_video" -i "$out/silent.mp4" \
    -itsoffset "$delay_audio" -f lavfi -i "aevalsrc='$up|$down':s=$rate:d=2.5" \
    -map 0:v -map 1:a -c:v copy -c:a aac -b:a 64k "${exact[@]}" "$out/$name.mp4"
  rm "$out/silent.mp4"
}
sound audio-late 48000 0 0.25
sound audio-early 44100 0.25 0

# The same tones without a picture, as music files have them. The loudness of the MP3 changes, and
# with it the size of its packets, so nobody can guess where a moment is in the file.
song() {
  local file=$1 volume=$2
  shift 2
  ffmpeg -v error -y -f lavfi \
    -i "aevalsrc='0.4*sin(2*PI*(200*t+600*t*t))*$volume|0.4*sin(2*PI*(4000*t-500*t*t))*$volume':s=44100:d=2.5" \
    "$@" -map_metadata -1 -fflags +bitexact -flags:a +bitexact "$out/$file"
}
song song.m4a 1 -c:a aac -b:a 64k
song song.mp3 "(0.02+gt(mod(t\\,0.8)\\,0.4))" -c:a libmp3lame -q:a 6

# 7. HDR: 10-bit HEVC in BT.2020, with each of the two brightness curves that phones record.
hdr() {
  local name=$1 curve=$2
  ffmpeg -v error -y -f lavfi -i color=size=320x180:rate=30 -frames:v 10 \
    -vf "$picture,scale=out_color_matrix=bt2020:out_range=tv,format=yuv420p10le" \
    -c:v libx265 -preset slow -crf 30 -tag:v hvc1 -pix_fmt yuv420p10le \
    -x265-params "log-level=error:pools=1:frame-threads=1:info=0:bframes=0:keyint=10:colorprim=bt2020:transfer=$curve:colormatrix=bt2020nc" \
    -color_range tv -colorspace bt2020nc -color_primaries bt2020 -color_trc "$curve" "${exact[@]}" "$out/$name.mp4"
}
hdr hdr-hlg arib-std-b67
hdr hdr-pq smpte2084
# Emulators have no decoder for 10-bit HEVC. Android 17's has one for 10-bit AV1, but its OpenGL
# cannot draw the result. So there is also an 8-bit clip, which every device can show.
ffmpeg -v error -y -f lavfi -i color=size=320x180:rate=30 -frames:v 10 \
  -vf "$picture,scale=out_color_matrix=bt2020:out_range=tv,format=yuv420p10le" \
  -c:v libaom-av1 -cpu-used 4 -crf 30 -g 10 -lag-in-frames 0 -pix_fmt yuv420p10le \
  -color_range tv -colorspace bt2020nc -color_primaries bt2020 -color_trc arib-std-b67 "${exact[@]}" "$out/hdr-av1.mp4"
ffmpeg -v error -y -f lavfi -i color=size=320x180:rate=30 -frames:v 10 \
  -vf "$picture,scale=out_color_matrix=bt2020:out_range=tv,format=yuv420p" \
  -c:v libx264 -preset veryslow -crf 30 -x264-params bframes=0:keyint=10 -pix_fmt yuv420p \
  -color_range tv -colorspace bt2020nc -color_primaries bt2020 -color_trc arib-std-b67 "${exact[@]}" "$out/hdr-8bit.mp4"

for file in "$out"/*.mp4; do
  ffprobe -v error -select_streams v -show_entries packet=pts_time -of csv=p=0 "$file" |
    awk -F, '{ printf "%.0f\n", $1 * 1000000 }' | sort -n > "${file%.mp4}.txt"
done

total=$(du -cb "$out"/* | tail -1 | cut -f1)
[ "$total" -le $((limit_kb * 1024)) ] || { echo "FAIL: the clips take $total bytes, more than $limit_kb KB" >&2; exit 1; }
echo "PASS: $(ls "$out"/*.mp4 | wc -l) clips, $total bytes"
