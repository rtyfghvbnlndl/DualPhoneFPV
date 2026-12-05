@echo off
setlocal
cd /d "%~dp0"
ffplay -hide_banner -loglevel warning -fflags nobuffer -flags low_delay -framedrop ^
  -probesize 32 -analyzeduration 0 -protocol_whitelist file,udp,rtp videolink.sdp
