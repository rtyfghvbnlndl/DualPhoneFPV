/*
 * VideoLink 遥控车 ESP32 固件（USB 串口 + 通用接收机协议输出）
 *
 * 手机 USB OTG -> ESP32 -> 输出：
 *   1) PWM：GPIO25 左电调 / GPIO26 右电调（50Hz，1000-2000us）
 *   2) PPM：GPIO27 汇总 8 通道（22.5ms 帧）
 *   3) 数字协议（三选一，运行时命令切换）：
 *        SBUS  GPIO17 TX，100000 8E2 反相（可改 NON_INVERTED_SBUS）
 *        CRSF  GPIO17 TX，420000 8N1，RC_CHANNELS_PACKED
 *        iBUS  GPIO17 TX，115200 8N1
 *
 * 串口命令（115200 8N1）：
 *   DRIVE <left> <right>\n   [-1,1] 差速（同时换算成 CH1=转向 CH2=油门）
 *   STOP\n
 *   PROTO OFF|SBUS|CRSF|IBUS\n
 *
 * 通道定义（通用遥控器语义）：CH1 转向，CH2 油门，CH3-16 中位。
 * 安全：400ms 无指令自动回中；上电中位 2 秒等待电调自检。
 * 注意：无霍尔/编码器，速度开环；手机 GPS 只用于 OSD。
 */

const int PIN_ESC_L = 25;
const int PIN_ESC_R = 26;
const int PIN_PPM = 27;
const int PIN_DIG_TX = 17;

const int PWM_CH_L = 0;
const int PWM_CH_R = 1;
const int PWM_FREQ = 50;
const int PWM_RES = 16;

const uint32_t FAILSAFE_MS = 400;
const float MAX_THROTTLE = 0.6f;   // 首次测试建议更低（0.3）

const bool NON_INVERTED_SBUS = false; // 大多数飞控 SBUS 为反相；若用非反相接收机改成 true

enum Proto { PROTO_OFF, PROTO_SBUS, PROTO_CRSF, PROTO_IBUS };
Proto proto = PROTO_OFF;
HardwareSerial dig(1);
bool digStarted = false;

uint16_t ch[16];
uint32_t lastCmdMs = 0;
bool failsafe = false;
uint32_t lastDigitalMs = 0;
uint32_t lastPpmMs = 0;
String lineBuf;

void initChannels() {
  for (int i = 0; i < 16; i++) ch[i] = 1500;
}

void escWrite(int channel, float v) {
  v = constrain(v, -1.0f, 1.0f) * MAX_THROTTLE;
  int us = 1500 + (int)(v * 500);
  uint32_t duty = (uint32_t)((float)us / 20000.0f * 65535.0f);
  ledcWrite(channel, duty);
}

void applyDrive(float l, float r) {
  l = constrain(l, -1.0f, 1.0f);
  r = constrain(r, -1.0f, 1.0f);
  escWrite(PWM_CH_L, l);
  escWrite(PWM_CH_R, r);
  float steer = (r - l) * 0.5f;
  float thr = (l + r) * 0.5f;
  ch[0] = 1500 + (int)(steer * 500);
  ch[1] = 1500 + (int)(thr * 500);
  lastCmdMs = millis();
  failsafe = false;
}

void neutral() {
  escWrite(PWM_CH_L, 0);
  escWrite(PWM_CH_R, 0);
  ch[0] = 1500;
  ch[1] = 1500;
  failsafe = true;
}

void startDigital(Proto p) {
  if (digStarted) {
    dig.end();
    digStarted = false;
  }
  proto = p;
  if (p == PROTO_OFF) return;
  switch (p) {
    case PROTO_SBUS:
      dig.begin(100000, SERIAL_8E2, -1, PIN_DIG_TX, !NON_INVERTED_SBUS);
      break;
    case PROTO_CRSF:
      dig.begin(420000, SERIAL_8N1, -1, PIN_DIG_TX, false);
      break;
    case PROTO_IBUS:
      dig.begin(115200, SERIAL_8N1, -1, PIN_DIG_TX, false);
      break;
    default:
      return;
  }
  digStarted = true;
}

void sendPpm() {
  uint32_t start = micros();
  for (int i = 0; i < 8; i++) {
    digitalWrite(PIN_PPM, HIGH);
    delayMicroseconds(ch[i]);
    digitalWrite(PIN_PPM, LOW);
    delayMicroseconds(400);
  }
  uint32_t elapsed = micros() - start;
  if (elapsed < 22500) delayMicroseconds(22500 - elapsed);
}

uint16_t toSbus(uint16_t us) {
  long v = (long)(us - 1000) * 1649 / 1000 + 172;
  return (uint16_t)constrain(v, 172, 1811);
}

void sendSbus() {
  uint8_t f[25];
  memset(f, 0, sizeof(f));
  f[0] = 0x0F;
  for (int i = 0; i < 16; i++) {
    uint16_t v = toSbus(ch[i]);
    f[1 + i * 11 / 8] |= (v << (i * 11 % 8)) & 0xFF;
    f[2 + i * 11 / 8] |= (v >> (8 - (i * 11 % 8))) & 0xFF;
  }
  f[23] = 0x00; // flags
  f[24] = 0x00; // end
  dig.write(f, 25);
}

uint8_t crc8DvbS2(const uint8_t *ptr, uint8_t len) {
  uint8_t crc = 0;
  for (uint8_t i = 0; i < len; i++) {
    crc ^= ptr[i];
    for (uint8_t j = 0; j < 8; j++) {
      crc = (crc & 0x80) ? (uint8_t)((crc << 1) ^ 0xD5) : (uint8_t)(crc << 1);
    }
  }
  return crc;
}

void sendCrsf() {
  uint8_t f[26];
  memset(f, 0, sizeof(f));
  f[0] = 0xC8; // address (CRSF)
  f[1] = 24;   // frame length: type + payload + crc
  f[2] = 0x16; // RC_CHANNELS_PACKED
  uint8_t *payload = &f[3];
  for (int i = 0; i < 16; i++) {
    uint16_t v = toSbus(ch[i]);
    payload[i * 11 / 8] |= (v << (i * 11 % 8)) & 0xFF;
    payload[i * 11 / 8 + 1] |= (v >> (8 - (i * 11 % 8))) & 0xFF;
  }
  f[25] = crc8DvbS2(&f[2], 23);
  dig.write(f, 26);
}

void sendIbus() {
  uint8_t f[32];
  f[0] = 0x20;
  f[1] = 0x40;
  uint16_t sum = 0xFFFF;
  for (int i = 0; i < 14; i++) {
    uint16_t v = ch[i];
    f[2 + i * 2] = v & 0xFF;
    f[3 + i * 2] = v >> 8;
    sum -= f[2 + i * 2];
    sum -= f[3 + i * 2];
  }
  f[30] = sum & 0xFF;
  f[31] = sum >> 8;
  dig.write(f, 32);
}

void handleLine(String s) {
  s.trim();
  if (s.startsWith("DRIVE")) {
    float l, r;
    if (sscanf(s.c_str(), "DRIVE %f %f", &l, &r) == 2) applyDrive(l, r);
  } else if (s.startsWith("STOP")) {
    neutral();
    lastCmdMs = millis();
  } else if (s.startsWith("PROTO")) {
    String p = s.substring(6);
    p.trim();
    p.toUpperCase();
    if (p == "SBUS") startDigital(PROTO_SBUS);
    else if (p == "CRSF") startDigital(PROTO_CRSF);
    else if (p == "IBUS") startDigital(PROTO_IBUS);
    else startDigital(PROTO_OFF);
  }
}

void setup() {
  Serial.begin(115200);
  pinMode(PIN_PPM, OUTPUT);
  digitalWrite(PIN_PPM, LOW);
  ledcSetup(PWM_CH_L, PWM_FREQ, PWM_RES);
  ledcAttachPin(PIN_ESC_L, PWM_CH_L);
  ledcSetup(PWM_CH_R, PWM_FREQ, PWM_RES);
  ledcAttachPin(PIN_ESC_R, PWM_CH_R);

  initChannels();
  neutral();
  delay(2000);
}

void loop() {
  while (Serial.available() > 0) {
    char c = Serial.read();
    if (c == '\n') {
      if (lineBuf.length() > 0) handleLine(lineBuf);
      lineBuf = "";
    } else if (c != '\r' && lineBuf.length() < 63) {
      lineBuf += c;
    }
  }

  if (!failsafe && millis() - lastCmdMs > FAILSAFE_MS) {
    neutral();
  }

  sendPpm();

  uint32_t now = millis();
  if (digStarted) {
    uint32_t interval = (proto == PROTO_IBUS) ? 7 : 10;
    if (now - lastDigitalMs >= interval) {
      lastDigitalMs = now;
      if (proto == PROTO_SBUS) sendSbus();
      else if (proto == PROTO_CRSF) sendCrsf();
      else sendIbus();
    }
  }
}
