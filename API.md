# openPlaud mobile API (T7 backend)

Base: https://your-server.example (your self-hosted backend)
Auth: header `Authorization: Bearer <T7_MOBILE_TOKEN>`  (in /home/klas/T7/.env)

GET  /api/mobile/recordings?limit=50&offset=0
       -> [{id,timestamp,duration,num_speakers,filename,direction,
            transcript,summary,in_memory,reviewed,pii[]}]
GET  /api/mobile/recordings/{id}                -> one Recording
DELETE /api/mobile/recordings/{id}[?purge_audio=true]  -> {ok} (remove from memory)
POST /api/mobile/recordings/{id}/summarize      -> {summary, cached}
POST /api/mobile/recordings/{id}/review  {reviewed:true}  -> {ok}
GET  /api/mobile/audio/{id}                     -> audio/mpeg stream

App screens (v0):
  Settings: server URL + token (paste once)
  Recordings list: date, duration, speakers, in-memory badge, reviewed check
  Detail: play audio, transcript (speaker-labeled), [Summarize] [Keep] [Delete from memory]
