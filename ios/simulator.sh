#!/usr/bin/env bash
# Opens both apps in Apple's simulator and takes pictures: simulator.sh <folder>. The tunnel itself does not run there.
set -euo pipefail
cd "$(dirname "$0")"
pictures=${1:?a folder for the pictures}; mkdir -p "$pictures"
phone=$(xcrun simctl list devices available -j | python3 -c '
import json, sys
found = [d["udid"] for runtime, devices in json.load(sys.stdin)["devices"].items() if "iOS" in runtime for d in devices if d["name"] == "iPhone 17"]
print(found[-1])')
for scheme in Csqtt MemoryCheck; do
  xcodebuild -project Csqtt.xcodeproj -scheme "$scheme" -configuration Release -destination "id=$phone" -derivedDataPath build/simulator CODE_SIGNING_ALLOWED=NO build -quiet
done
xcrun simctl bootstatus "$phone" -b
trap 'xcrun simctl shutdown "$phone"' EXIT
apps=build/simulator/Build/Products/Release-iphonesimulator
wait=12 words=
look() {  # look <bundle> <picture> [<setting> <value>]: opened (with $words), still alive $wait seconds later, pictured
  xcrun simctl terminate "$phone" "$1" 2>/dev/null || true
  [ $# -lt 4 ] || xcrun simctl spawn "$phone" defaults write "$1" "$3" -string "$4"
  xcrun simctl launch "$phone" "$1" $words
  sleep "$wait"
  xcrun simctl io "$phone" screenshot "$pictures/$2.png"
  xcrun simctl spawn "$phone" launchctl list | grep "UIKitApplication:$1" || { echo "$1 is gone" >&2; exit 1; }
}
xcrun simctl install "$phone" "$apps/Csqtt.app"
xcrun simctl install "$phone" "$apps/MemoryCheck.app"
look org.csqtt.app app-empty
# sealed, as the panels give it: vpn.example.com:46000, calls from the server
look org.csqtt.app app-link link 'csqtt://TfpdMbIxlTzZQ1e6pBQmX-EM8aB1ssN0jacVRIi5abdbWObKC8tZFes-L8VmrdbDWYdA0GVxlLJMUqNKocpYb3SeQS-vbbpv996AsagrXUI-0dVzIdOh_YuKzmo911aFp18ZBLRgkwQxBdANGgFhL6LrmZoU'
look org.csqtt.memorycheck check-empty
look org.csqtt.memorycheck check-ready place 'csqttcheck://run?peer=192.0.2.1:56000&password=x&turn=192.0.2.1:3478&user=u&pass=p&tunnel=203.0.113.7&past=198.51.100.7'
# nobody answers at these addresses: the core starts, asks, and ends cleanly when told to
wait=75 words='-start YES'
look org.csqtt.memorycheck check-nobody
report=$(xcrun simctl get_app_container "$phone" org.csqtt.memorycheck data)/Documents/memory-check.txt
cp "$report" "$pictures/"
grep -q 'Stop: code 0' "$report" && grep -q 'refused: yes' "$report" || { echo "the core did not end cleanly" >&2; tail -20 "$report"; exit 1; }
