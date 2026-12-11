/*
 * VideoLink MJPEG 采集助手
 *
 * OV5640 的 JPEG 模式会把 buffer 补到 sizeimage（720p 时每帧 900KB，
 * 真实 JPEG 只有 ~35KB）。ffmpeg -c:v copy 会把 padding 一起写进管道，
 * 白白多搬 27MB/s。这个程序直接读 V4L2，按最后一个 FFD9 截断，
 * 以 [4 字节大端长度][JPEG 数据] 的格式写到 stdout，主服务零解析。
 *
 * 用法： videolink_mjpeg <width> <height> <fps>
 */
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/select.h>
#include <time.h>
#include <unistd.h>
#include <linux/videodev2.h>

#define DEV "/dev/video0"
#define NBUF 4

static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static int write_all(int fd, const void *buf, size_t len) {
    const unsigned char *p = buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static void put_u32(unsigned char *p, uint32_t v) {
    p[0] = (unsigned char)(v >> 24);
    p[1] = (unsigned char)(v >> 16);
    p[2] = (unsigned char)(v >> 8);
    p[3] = (unsigned char)v;
}

int main(int argc, char **argv) {
    int w = argc > 1 ? atoi(argv[1]) : 1280;
    int h = argc > 2 ? atoi(argv[2]) : 720;
    int fps = argc > 3 ? atoi(argv[3]) : 30;
    if (w <= 0 || h <= 0) return 2;

    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    int fd = open(DEV, O_RDWR | O_NONBLOCK);
    if (fd < 0) { perror("open " DEV); return 1; }

    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(fd, VIDIOC_G_FMT, &fmt) < 0) { perror("VIDIOC_G_FMT"); return 1; }
    fmt.fmt.pix.width = (uint32_t)w;
    fmt.fmt.pix.height = (uint32_t)h;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_JPEG;
    fmt.fmt.pix.field = V4L2_FIELD_NONE;
    if (ioctl(fd, VIDIOC_S_FMT, &fmt) < 0) { perror("VIDIOC_S_FMT"); return 1; }

    struct v4l2_streamparm parm;
    memset(&parm, 0, sizeof(parm));
    parm.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(fd, VIDIOC_G_PARM, &parm) == 0) {
        parm.parm.capture.timeperframe.numerator = 1;
        parm.parm.capture.timeperframe.denominator = (uint32_t)fps;
        ioctl(fd, VIDIOC_S_PARM, &parm);
    }

    struct v4l2_requestbuffers req;
    memset(&req, 0, sizeof(req));
    req.count = NBUF;
    req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    req.memory = V4L2_MEMORY_MMAP;
    if (ioctl(fd, VIDIOC_REQBUFS, &req) < 0) { perror("VIDIOC_REQBUFS"); return 1; }

    void *buf[NBUF];
    size_t len[NBUF];
    unsigned got = req.count;
    if (got > NBUF) got = NBUF;
    for (unsigned i = 0; i < got; i++) {
        struct v4l2_buffer b;
        memset(&b, 0, sizeof(b));
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        b.memory = V4L2_MEMORY_MMAP;
        b.index = i;
        if (ioctl(fd, VIDIOC_QUERYBUF, &b) < 0) { perror("VIDIOC_QUERYBUF"); return 1; }
        len[i] = b.length;
        buf[i] = mmap(NULL, b.length, PROT_READ | PROT_WRITE, MAP_SHARED, fd, b.m.offset);
        if (buf[i] == MAP_FAILED) { perror("mmap"); return 1; }
        if (ioctl(fd, VIDIOC_QBUF, &b) < 0) { perror("VIDIOC_QBUF"); return 1; }
    }

    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(fd, VIDIOC_STREAMON, &type) < 0) { perror("VIDIOC_STREAMON"); return 1; }

    unsigned long long frames = 0;
    while (!g_stop) {
        fd_set fds;
        FD_ZERO(&fds);
        FD_SET(fd, &fds);
        struct timeval tv = {0, 200000};         /* 200ms，方便响应退出信号 */
        int r = select(fd + 1, &fds, NULL, NULL, &tv);
        if (r < 0) {
            if (errno == EINTR) continue;
            perror("select");
            break;
        }
        if (r == 0) continue;

        struct v4l2_buffer b;
        memset(&b, 0, sizeof(b));
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        b.memory = V4L2_MEMORY_MMAP;
        if (ioctl(fd, VIDIOC_DQBUF, &b) < 0) {
            if (errno == EAGAIN) continue;
            if (errno == EINTR) continue;
            perror("VIDIOC_DQBUF");
            break;
        }

        unsigned char *p = buf[b.index];
        unsigned n = b.bytesused;
        unsigned real = 0;
        if (n >= 4 && p[0] == 0xFF && p[1] == 0xD8) {
            for (int i = (int)n - 2; i >= 0; i--) {
                if (p[i] == 0xFF && p[i + 1] == 0xD9) { real = (unsigned)i + 2; break; }
            }
        }
        if (real >= 4) {
            unsigned char hdr[4];
            put_u32(hdr, real);
            if (write_all(STDOUT_FILENO, hdr, 4) < 0 ||
                write_all(STDOUT_FILENO, p, real) < 0) {
                ioctl(fd, VIDIOC_QBUF, &b);
                break;                            /* 主进程已退出 */
            }
            frames++;
        }
        ioctl(fd, VIDIOC_QBUF, &b);
    }

    ioctl(fd, VIDIOC_STREAMOFF, &type);
    for (unsigned i = 0; i < got; i++) munmap(buf[i], len[i]);
    close(fd);
    fprintf(stderr, "videolink_mjpeg: %llu frames\n", frames);
    return 0;
}
