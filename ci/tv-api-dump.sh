#!/usr/bin/env bash
# Saves real answers of YouTube's TV interface (not signed in) so the parser can be checked.
set -u
mkdir -p api
UA='Mozilla/5.0 (Linux armeabi-v7a; Android 7.1.2; Fire OS 6.0) Cobalt/22.lts.3.306369-gold (unlike Gecko) v8/8.8.278.8-jit gles Starboard/13, Amazon_ATV_mediatek8695_2019/NS6294 (Amazon, AFTMM, Wireless) com.amazon.firetv.youtube/22.3.r2.v66.0'
ctx() {
  printf '{"context":{"client":{"clientName":"TVHTML5","clientVersion":"7.20260901.15.00","clientScreen":"WATCH","userAgent":"%s","browserName":"Cobalt","browserVersion":"22.lts.3.306369-gold","tvAppInfo":{"appQuality":"TV_APP_QUALITY_FULL_ANIMATION","zylonLeftNav":true},"webpSupport":false,"animatedWebpSupport":true,"hl":"fr","gl":"FR","acceptLanguage":"fr","acceptRegion":"FR","utcOffsetMinutes":60},"user":{"enableSafetyMode":false}},"racyCheckOk":true,"contentCheckOk":true,%s}' "$UA" "$1"
}
call() { # name endpoint body
  curl -s -m 30 "https://www.youtube.com/youtubei/v1/$2?prettyPrint=false" \
    -H "Content-Type: application/json" -H "User-Agent: $UA" \
    -H "X-Youtube-Client-Name: 7" -H "X-Youtube-Client-Version: 7.20260901.15.00" \
    -H "Origin: https://www.youtube.com" -H "Referer: https://www.youtube.com/tv" \
    --data "$3" > "api/$1.json"
  echo "$1: $(wc -c < api/$1.json) bytes"
}
call home browse "$(ctx '"browseId":"default"')"
call what_to_watch browse "$(ctx '"browseId":"FEwhat_to_watch"')"
call music browse "$(ctx '"browseId":"FEtopics_music"')"
call subscriptions browse "$(ctx '"browseId":"FEsubscriptions"')"
call channel browse "$(ctx '"browseId":"UCWeg2Pkate69NFdBeuRFTAw"')"
call player player "$(ctx '"videoId":"dQw4w9WgXcQ"')"
call next next "$(ctx '"videoId":"dQw4w9WgXcQ"')"
# Continuation of the home page, if any.
cont=$(python3 -c "
import re
s=open('api/home.json').read()
m=re.findall(r'\"(?:continuation|token)\":\"([A-Za-z0-9_\-%=]{40,})\"',s)
print(m[0] if m else '')")
[ -n "$cont" ] && call home_cont browse "$(ctx "\"continuation\":\"$cont\"")"
# Player variants: which one gives the history ("playbackTracking") links?
pid=$(curl -s -m 30 https://www.youtube.com/iframe_api | grep -oE 'player\\?/[a-z0-9]{8}' | head -1 | grep -oE '[a-z0-9]{8}$')
sts=$(curl -s -m 30 "https://www.youtube.com/s/player/$pid/player_ias.vflset/en_US/base.js" | grep -oE 'signatureTimestamp:[0-9]+' | head -1 | cut -d: -f2)
echo "player $pid sts $sts" | tee api/player-info.txt
call player_sts player "$(ctx "\"videoId\":\"dQw4w9WgXcQ\",\"playbackContext\":{\"contentPlaybackContext\":{\"signatureTimestamp\":${sts:-0}}}")"
OLD=$(ctx "\"videoId\":\"dQw4w9WgXcQ\",\"playbackContext\":{\"contentPlaybackContext\":{\"signatureTimestamp\":${sts:-0}}}" | sed 's/7.20260901.15.00/5.20260901/')
call player_v5 player "$OLD"
for f in api/player*.json; do python3 -c "
import json,sys
d=json.load(open('$f'))
print('$f', d.get('playabilityStatus',{}).get('status'), d.get('playabilityStatus',{}).get('reason'), 'tracking' if 'playbackTracking' in d else 'NO tracking')" | tee -a api/player-info.txt; done

# Can the sign-in client be found the way the app will do it?
page=$(curl -s -m 30 -A 'Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version' -H 'Accept-Language: en-US' https://www.youtube.com/tv)
js=$(echo "$page" | grep -oE '<script\s+id="base-js"\s+src="[^"]+"' | sed -E 's/.*src="([^"]+)"/\1/')
echo "tv script: $js" | tee api/signin.txt
if [ -n "$js" ]; then
  body=$(curl -s -m 30 "https://www.youtube.com$js")
  echo "$body" | grep -oE 'clientId:"[^"]+",[^"]*?:"[^"]+"' | head -1 | sed -E 's/clientId:"([^"]{12})[^"]*".*/client id found: \1…/' | tee -a api/signin.txt
fi
