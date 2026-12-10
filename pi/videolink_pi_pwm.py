#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VideoLink 树莓派遥控车执行器：GPIO12(PWM0) 驱动电调，GPIO13(PWM1) 驱动舵机。

接收 videolink-pi 转发过来的遥控指令（Unix 数据报套接字，JSON）：
    {"cmd":"car","t":0.35,"s":-0.2}      # t=油门 -1..1（+前进），s=转向 -1..1（+右）
    {"cmd":"arm","on":true}              # 解锁/上锁（无人机模式下也用）
    {"cmd":"stop"} / {"cmd":"aistop"}    # 立即回中位并上锁

输出标准模拟电调/舵机信号：50Hz，1000–2000µs（1500 中位）。
安全策略：
  * 启动先输出 3 秒中位，再要求油门回中 200ms 才解锁；
  * 400ms 收不到指令立即回中位（失控保护）；
  * --max-throttle 限制最大油门（默认 0.5，第一次测试请架空车轮）；
  * 退出时输出中位并停止 PWM。

手感：
  * --throttle-expo 0.35  前段柔和、后段跟手的指数曲线；
  * --slew-per-sec 3.0    限加速率，避免起步电流冲击。

后端优先级：pigpio（硬件定时，推荐）→ /sys/class/pwm → RPi.GPIO 软件 PWM。
GPIO12/13 即 BCM2835 的 PWM0/PWM1 通道。
"""

import argparse
import json
import os
import select
import signal
import socket
import sys
import time

DEFAULTS = dict(
    esc_gpio=12,          # PWM0
    servo_gpio=13,        # PWM1
    freq=50,
    esc_min=1000, esc_mid=1500, esc_max=2000,
    servo_min=1000, servo_mid=1500, servo_max=2000,
    max_throttle=0.5,
    throttle_expo=0.35,
    slew_per_sec=3.0,
    failsafe_ms=400,
    arm_seconds=3.0,
    center_deadband=0.08,
    invert_throttle=False,
    invert_steer=False,
    socket_path="/run/videolink-pi/cmd.sock",
)


# --------------------------------------------------------------------------- #
# PWM 后端
# --------------------------------------------------------------------------- #

class PigpioBackend:
    name = "pigpio"

    def __init__(self, pins):
        import pigpio
        self.pi = pigpio.pi()
        if not self.pi.connected:
            raise RuntimeError("pigpiod 没在跑（sudo systemctl start pigpiod）")
        self.pins = pins
        for gpio in pins:
            self.pi.set_mode(gpio, pigpio.OUTPUT)
            self.pi.set_servo_pulsewidth(gpio, 0)

    def set_us(self, gpio, us):
        self.pi.set_servo_pulsewidth(gpio, int(round(us)))

    def close(self):
        for gpio in self.pins:
            try:
                self.pi.set_servo_pulsewidth(gpio, 0)
                self.pi.set_mode(gpio, 0)
            except Exception:
                pass
        try:
            self.pi.stop()
        except Exception:
            pass


class SysfsBackend:
    name = "sysfs"

    def __init__(self, pins, freq):
        base = "/sys/class/pwm/pwmchip0"
        if not os.path.isdir(base):
            raise RuntimeError("没有 /sys/class/pwm/pwmchip0")
        self.period = int(1e9 / freq)
        self.paths = {}
        # pwm0/pwm1 与 GPIO12/13 的对应关系由设备树决定，按顺序映射
        for idx, gpio in enumerate(pins):
            ch = os.path.join(base, f"pwm{idx}")
            if not os.path.isdir(ch):
                try:
                    with open(os.path.join(base, "export"), "w") as f:
                        f.write(str(idx))
                except OSError as exc:
                    raise RuntimeError(f"export pwm{idx} 失败: {exc}")
                time.sleep(0.2)
            with open(os.path.join(ch, "period"), "w") as f:
                f.write(str(self.period))
            self.paths[gpio] = ch
            with open(os.path.join(ch, "enable"), "w") as f:
                f.write("0")

    def set_us(self, gpio, us):
        ch = self.paths[gpio]
        duty = max(0, min(self.period - 1, int(us * 1000)))
        with open(os.path.join(ch, "duty_cycle"), "w") as f:
            f.write(str(duty))
        with open(os.path.join(ch, "enable"), "w") as f:
            f.write("1")

    def close(self):
        for ch in self.paths.values():
            try:
                with open(os.path.join(ch, "enable"), "w") as f:
                    f.write("0")
            except OSError:
                pass


class GpioBackend:
    name = "RPi.GPIO(软件PWM)"

    def __init__(self, pins, freq):
        import RPi.GPIO as GPIO
        self.GPIO = GPIO
        GPIO.setwarnings(False)
        GPIO.setmode(GPIO.BCM)
        self.pwm = {}
        for gpio in pins:
            GPIO.setup(gpio, GPIO.OUT)
            p = GPIO.PWM(gpio, freq)
            p.start(7.5)                 # 1500us @50Hz
            self.pwm[gpio] = p

    def set_us(self, gpio, us):
        self.pwm[gpio].ChangeDutyCycle(max(0.0, min(100.0, us / 20000.0 * 100.0)))

    def close(self):
        for p in self.pwm.values():
            try:
                p.stop()
            except Exception:
                pass
        try:
            self.GPIO.cleanup()
        except Exception:
            pass


def open_backend(args):
    pins = [args.esc_gpio, args.servo_gpio]
    errors = []
    for cls in (PigpioBackend, SysfsBackend, GpioBackend):
        try:
            if cls is SysfsBackend or cls is GpioBackend:
                be = cls(pins, args.freq)
            else:
                be = cls(pins)
            print(f"[pwm] backend: {be.name}", flush=True)
            return be
        except Exception as exc:
            errors.append(f"{cls.__name__}: {exc}")
    raise SystemExit("没有可用的 PWM 后端:\n  " + "\n  ".join(errors))


# --------------------------------------------------------------------------- #
# 指令 -> 脉宽
# --------------------------------------------------------------------------- #

def clamp(v, lo=-1.0, hi=1.0):
    return max(lo, min(hi, v))


class Output:
    def __init__(self, args, backend):
        self.a = args
        self.be = backend
        self.armed = False
        self.center_since = None
        self.tgt_t = 0.0
        self.cur_t = 0.0
        self.tgt_s = 0.0
        self.last_tick = time.monotonic()
        self.last_cmd = 0.0
        self.last_log = 0.0
        self.esc_us = args.esc_mid
        self.servo_us = args.servo_mid

    def write(self, esc_us, servo_us):
        self.esc_us, self.servo_us = esc_us, servo_us
        self.be.set_us(self.a.esc_gpio, esc_us)
        self.be.set_us(self.a.servo_gpio, servo_us)

    def neutral(self):
        self.write(self.a.esc_mid, self.a.servo_mid)

    def expo(self, t):
        """指数曲线：前段柔和、后段跟手，赛车游戏的常规手感。"""
        e = max(0.0, min(0.9, self.a.throttle_expo))
        x = abs(clamp(t))
        y = (1.0 - e) * x + e * x * x * x
        return y if t >= 0 else -y

    def throttle_to_us(self, t):
        a = self.a
        t = self.expo(t) * a.max_throttle
        if a.invert_throttle:
            t = -t
        if t >= 0:
            return a.esc_mid + t * (a.esc_max - a.esc_mid)
        return a.esc_mid + t * (a.esc_mid - a.esc_min)

    def steer_to_us(self, s):
        a = self.a
        s = clamp(s)
        if a.invert_steer:
            s = -s
        if s >= 0:
            return a.servo_mid + s * (a.servo_max - a.servo_mid)
        return a.servo_mid + s * (a.servo_mid - a.servo_min)

    def handle(self, msg):
        cmd = msg.get("cmd")
        now = time.monotonic()
        if cmd == "car":
            t = float(msg.get("t", 0.0))
            s = float(msg.get("s", 0.0))
            self.last_cmd = now
            # 油门回中一小会儿才解锁，避免上电瞬间猛冲
            if not self.armed:
                if abs(t) < self.a.center_deadband and abs(s) < 0.5:
                    if self.center_since is None:
                        self.center_since = now
                    elif now - self.center_since > 0.2:
                        self.armed = True
                        print("[pwm] armed (油门已回中)", flush=True)
                else:
                    self.center_since = None
                self.neutral()
                return
            self.tgt_t = t
            self.tgt_s = s
        elif cmd == "arm":
            self.armed = bool(msg.get("on"))
            if not self.armed:
                self.neutral()
            print(f"[pwm] arm={self.armed}", flush=True)
        elif cmd in ("stop", "aistop"):
            self.armed = False
            self.cur_t = 0.0
            self.tgt_t = 0.0
            self.neutral()
            print("[pwm] stop -> neutral", flush=True)

    def tick(self):
        now = time.monotonic()
        dt = max(0.0, min(0.2, now - self.last_tick))
        self.last_tick = now
        if self.armed:
            step = self.a.slew_per_sec * dt
            if self.cur_t < self.tgt_t:
                self.cur_t = min(self.tgt_t, self.cur_t + step)
            elif self.cur_t > self.tgt_t:
                self.cur_t = max(self.tgt_t, self.cur_t - step)
            self.write(self.throttle_to_us(self.cur_t), self.steer_to_us(self.tgt_s))
        if self.armed and now - self.last_cmd > self.a.failsafe_ms / 1000.0:
            self.armed = False
            self.center_since = None
            self.cur_t = 0.0
            self.tgt_t = 0.0
            self.neutral()
            print("[pwm] 失控保护：回中位", flush=True)
        if now - self.last_log > 2.0:
            self.last_log = now
            print(f"[pwm] esc={self.esc_us:.0f}us servo={self.servo_us:.0f}us "
                  f"armed={self.armed}", flush=True)


# --------------------------------------------------------------------------- #
# 主循环
# --------------------------------------------------------------------------- #

def run_test(args, out):
    """台架测试：舵机左右扫，电调 1500->慢升->回中。车轮必须架空！"""
    print("[test] 舵机扫动 + 电调缓升（车轮请架空）", flush=True)
    for _ in range(2):
        for us in (1000, 2000, 1500):
            out.write(args.esc_mid, us)
            time.sleep(0.8)
    out.armed = True
    for pct in (0.1, 0.2, 0.3, 0.2, 0.1, 0.0, -0.1, -0.2, 0.0):
        out.write(out.throttle_to_us(pct), args.servo_mid)
        print(f"[test] throttle {pct:+.1f} -> {out.throttle_to_us(pct):.0f}us", flush=True)
        time.sleep(1.0)
    out.armed = False
    out.neutral()


def main(argv=None):
    ap = argparse.ArgumentParser(description="树莓派 PWM 电调/舵机驱动")
    for k, v in DEFAULTS.items():
        if isinstance(v, bool):
            ap.add_argument("--" + k.replace("_", "-"), action="store_true", default=v)
        else:
            ap.add_argument("--" + k.replace("_", "-"), type=type(v), default=v)
    ap.add_argument("--test", action="store_true", help="台架自检（车轮架空！）")
    ap.add_argument("--dry-run", action="store_true", help="只打印，不驱动 GPIO")
    args = ap.parse_args(argv)

    backend = None if args.dry_run else open_backend(args)
    if args.dry_run:
        class _Dummy:
            name = "dry-run"
            def set_us(self, gpio, us): pass
            def close(self): pass
        backend = _Dummy()
        print("[pwm] backend: dry-run", flush=True)

    out = Output(args, backend)

    def bye(*_):
        out.armed = False
        out.neutral()
        time.sleep(0.05)
        backend.close()
        sys.exit(0)

    signal.signal(signal.SIGTERM, bye)
    signal.signal(signal.SIGINT, bye)

    if args.test:
        run_test(args, out)
        backend.close()
        return 0

    # 上电先给中位，等电调初始化
    out.neutral()
    print(f"[pwm] 中位 {args.arm_seconds:.0f}s，等待电调初始化…", flush=True)
    time.sleep(args.arm_seconds)

    path = args.socket_path
    os.makedirs(os.path.dirname(path), exist_ok=True)
    try:
        os.unlink(path)
    except FileNotFoundError:
        pass
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
    sock.bind(path)
    os.chmod(path, 0o666)
    print(f"[pwm] listening on {path}", flush=True)

    while True:
        try:
            r, _, _ = select.select([sock], [], [], 0.033)   # 30Hz 更新输出
            if r:
                data = sock.recv(4096)
                try:
                    msg = json.loads(data.decode("utf-8", "replace"))
                except ValueError:
                    msg = None
                if isinstance(msg, dict):
                    out.handle(msg)
            out.tick()
        except Exception as exc:
            print(f"[pwm] error: {exc}", flush=True)
            out.armed = False
            out.neutral()
            time.sleep(0.2)


if __name__ == "__main__":
    sys.exit(main())
