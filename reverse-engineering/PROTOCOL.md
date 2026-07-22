# LA518 (AIDVRLink) BLE protocol — reverse-engineering notes

Device: **LA518**, name "AIDVRLink 518A01B0", serial "518A01B0613 0005".
Chipset: Actions ATS2837 (dual-mode BT5.0). Vendor app: AI DVR Link (Kinghal).
Capture: `capture-01-pairing-sync.btsnoop` (Pixel 10 HCI snoop, 1 pairing + sync of a
throwaway recording tagged "xink_test").

## Good news up front
- **Cleartext. No encryption, no auth handshake, no obfuscation.** The single biggest RE
  risk is absent.
- Control + file transfer both ride **BLE GATT** (not Classic/RFCOMM as first guessed —
  the RFCOMM traffic in the capture is unrelated/handshake noise).

## GATT map (vendor services)
Two custom services; the app uses the `0xf0f0` one for everything:

| Handle | Char UUID | Role |
|--------|-----------|------|
| 0x0022 | 0xf0f1 | **command write** (app → pen) |
| 0x0024 | 0xf0f2 | **response notify** (pen → app) |
| 0x002a | 0xf0f4 | **file-data notify** (pen → app, raw MP3 chunks) |
| (also) | 0xe0e0/e0e1/e0e2, 128-bit e49a30xx…, d19f1b1f… | secondary/unused in this flow |

## Frame format  ✅ FULLY RESOLVED
`80 08 02 <op> <len> <payload[len]> <crc16>`
- `80 08 02` fixed prefix; `<op>` command; `<len>` payload length.
- **CRC = CRC-16/ARC** (poly 0x8005 reflected / 0xA001, init 0x0000, no xorout),
  appended **big-endian**. Verified against 6 captured frames — 100% match.
- Python: `crc = 0`; per byte `crc ^= b; 8× (crc = (crc>>1)^0xA001 if crc&1 else crc>>1)`.

## Commands decoded (write to 0xf0f1 → notify on 0xf0f2)
| op | meaning | evidence |
|----|---------|----------|
| 0x01 | get serial | resp `…01 0f "518A01B0613 0005"` |
| 0x02 | session/handshake | `80080202000000` ↔ resp `…02 0100 5fe9` |
| 0x03 | set device id/name | write `…03 11 "1392550"…` |
| 0x04 | set clock | write `…04 06 1a 07 15 0e 3b 25` (Y M D h m s-ish) |
| 0x05 | recording detail | resp carries tag ASCII "xink_test" + sizes |
| 0x0a | **list recording entry** | resp `…0a 14 "20260721204657" 0001507C 01…` = **filename(ts) + size 86140 B** |
| 0x0b | **select / start transfer** | write `…0b 12 "20260721204657"`; resp `…0b 05 0000 01507c` (size) |
| 0x0d | **delete recording (permanent)** | write `…0d 0e "20260721151345"`; resp `…0d 01 00` = OK |
| 0x0f | status/battery/mode | resp `…0f 14 00 <batt> 01 <sw> 1e …` — payload **byte[1]=battery %** (0x64=100), **byte[3]=slide switch** (`0x01`=meeting, `0x02`=call; reports `0x00` until the switch is first moved after power-on). Decoded by calibration: two frames identical except byte[3] flips with the physical switch. |
| 0x15 | recycle-bin list/step | resp echoes file being binned; app sends before 0x0d |
| 0x03 | **connect ID handshake** | write `…03 11 "139255"` + zero-pad to 17 B. Sent right after 0x02 on connect; pen seems to require it before accepting commands. |
| 0x04 | set clock | `04 06 <YY> <MM> <DD> <hh> <mm> <ss>` e.g. `06 1a 07 15 0f 37 02` = 2026-07-21 15:55:02 (byte0=0x06 const/dow) |
| 0x06,0x07,0x08 | **save/finalize a recording** | sent (empty payload) after STOP; pen responds with the new file's timestamp+size → the recording is now on flash |
| 0x17,0x18 | misc state polls | short acks |
| 0x1a | **record control** | `1a 01 01` = **START recording**, `1a 01 00` = **STOP**. Confirmed against play/pause in AI DVR Link → new file 20260721155907 saved. |
| 0x1f | get device name | resp "AIDVRLink 518A01B0" |

## Connect handshake (what AI DVR sends on connect — replicate this order)
0x02 (handshake) → 0x03 (ID "139255", 17-byte zero-padded) → 0x01 (serial) →
0x04 (set clock) → 0x05 (detail) → 0x18 → 0x0a (list) → 0x17.
Minimum for command acceptance: **0x02 then 0x03**.

## Record + auto-record (wish #2)
Hold the BLE connection open → pen stays awake (no button/long-press). To record:
`0x1a 01` (start) … `0x1a 00` (stop) … then 0x06/0x08/0x07 to finalize → file on flash.
Physical: the pen's slide switch must be on **"call"** for call audio (vs "meeting"/ambient).

## List loop
`0x0a` returns one entry per response: `0a 14 <idx> <ts14> <size4 BE> <flag>`.
End-of-list marker: `0a 01 02`. Loop 0x0a until the `02` marker.

## Delete flow (from capture 2 — "move to bin" + "empty bin")
Per file: `0x15` (bin step, pen echoes the file) then `0x0d <ts>` (purge) → `0d 01 00` OK.
Direct `0x0d <ts>` alone is likely sufficient; replicate 0x15→0x0d to match the app exactly.

## File transfer
After `0x0b` (select by timestamp filename), the pen streams the file as **GATT
notifications on 0xf0f4 (0x002a)**, payload = **raw MP3** (frames start `FF F3` = MPEG-1
Layer III). Chunked; reassemble in order → the .mp3. Size known in advance from 0x0a/0x0b.

## What remains to fully implement
1. Confirm the CRC16 variant (looks like CCITT/Modbus — brute-check against captured frames).
2. Exact 0x0a listing loop (how the app enumerates all files) + any per-chunk ack on transfer.
3. Delete-after-sync command (so the pen frees space) — capture that action.
4. Implement a BLE client in the openPlaud Android app: connect → 0x02 handshake →
   loop 0x0a to list → per file 0x0b + reassemble 0xf0f4 notifications → upload to T7
   `/call/upload` → optional delete. Then a "Sync over Bluetooth" button.

## Next capture needed
One more snoop with: (a) multiple recordings on the pen (to see the full list loop), and
(b) deleting a recording via the app (to catch the delete opcode).
