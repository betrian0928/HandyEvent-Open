"""
事件相机 + RGB 联合标定（离线 PC 处理）

用法：
    1. 在 app 里录制一段标定视频：
       - 打开闪烁棋盘格 HTML
       - 按录制键，手动 4 点对齐期间慢慢移动相机组件
       - 录 30-60 秒，覆盖不同距离/角度
    2. 从手机拉录制文件（事件 + MP4 + meta.json）到电脑
    3. 运行：
       python calibrate_offline.py --session /path/to/session_dir/

输出：
    session_dir/calibration_result.json — 含 K_event, K_rgb, R, T, RMS

依赖：
    pip install metavision-core opencv-python numpy
"""

import os
import sys
import json
import argparse
import numpy as np
import cv2

try:
    from metavision_core.event_io import EventsIterator
    HAS_METAVISION = True
except ImportError:
    HAS_METAVISION = False
    print("WARNING: metavision SDK not found. Use --events-format raw_evt3 only")


# ── 棋盘格配置 ─────────────────────────────────────────────────────────
PATTERN_COLS = 9      # 内角点列数
PATTERN_ROWS = 6      # 内角点行数
SQUARE_SIZE  = 0.030  # 米

EVENT_W, EVENT_H = 1280, 720


def make_object_points():
    """生成棋盘格 3D 模板坐标"""
    obj = np.zeros((PATTERN_COLS * PATTERN_ROWS, 3), np.float32)
    obj[:, :2] = np.mgrid[0:PATTERN_COLS, 0:PATTERN_ROWS].T.reshape(-1, 2)
    obj *= SQUARE_SIZE
    return obj


# ── 事件累积 ───────────────────────────────────────────────────────────

def accumulate_events_window(events_x, events_y, events_t, t_start, t_end, w, h):
    """累积时间窗口内事件成灰度图"""
    mask = (events_t >= t_start) & (events_t <= t_end)
    xs = events_x[mask]
    ys = events_y[mask]

    frame = np.zeros((h, w), dtype=np.float32)
    valid = (xs >= 0) & (xs < w) & (ys >= 0) & (ys < h)
    xs = xs[valid]; ys = ys[valid]
    np.add.at(frame, (ys, xs), 1.0)

    if frame.max() > 0:
        frame = cv2.equalizeHist((frame / frame.max() * 255).astype(np.uint8))
    else:
        frame = frame.astype(np.uint8)
    return frame


def load_events_metavision(events_path):
    """用 Metavision SDK 加载所有事件"""
    print(f"Loading events from {events_path} via Metavision SDK...")
    mv_it = EventsIterator(events_path, delta_t=100_000)
    chunks = []
    for ev in mv_it:
        if ev.size > 0:
            chunks.append(np.array(ev))
    events = np.concatenate(chunks)
    print(f"Loaded {len(events)} events, span: "
          f"{events['t'][0]/1e6:.2f}s → {events['t'][-1]/1e6:.2f}s")
    return events['x'].astype(np.int32), events['y'].astype(np.int32), events['t'].astype(np.int64)


def load_events_raw_evt3(events_path):
    """用纯 Python 解析 EVT3 raw 字节流（如果没有 Metavision SDK）"""
    print(f"Loading events from {events_path} via raw EVT3 parser...")
    data = np.fromfile(events_path, dtype=np.uint16)

    xs, ys, ts = [], [], []
    current_y = 0
    time_high = 0
    time_low = 0
    time_high_epoch = 0
    last_time_high = 0

    for token in data:
        t_type = (token >> 12) & 0xF
        payload = token & 0xFFF
        if t_type == 0x0:    # Y address
            current_y = payload & 0x7FF
        elif t_type == 0x2:  # single CD event
            xs.append(payload & 0x7FF)
            ys.append(current_y)
            ts.append(time_high_epoch + (time_high << 12) + time_low)
        elif t_type == 0x6:  # TIME_LOW
            time_low = payload
        elif t_type == 0x8:  # TIME_HIGH
            if payload < last_time_high:
                time_high_epoch += (1 << 24)
            last_time_high = payload
            time_high = payload
        # 0x4/0x5 (vect events) 略，标定不需要稠密事件

    print(f"Loaded {len(xs)} events")
    return np.array(xs, dtype=np.int32), np.array(ys, dtype=np.int32), np.array(ts, dtype=np.int64)


# ── 角点检测 ───────────────────────────────────────────────────────────

DETECT_FLAGS = (cv2.CALIB_CB_ADAPTIVE_THRESH |
                cv2.CALIB_CB_NORMALIZE_IMAGE)


def detect_chessboard(gray, pattern=(PATTERN_COLS, PATTERN_ROWS)):
    """尝试多种预处理找棋盘格角点"""
    for img in (gray,
                cv2.GaussianBlur(gray, (5, 5), 0),
                cv2.equalizeHist(gray)):
        found, corners = cv2.findChessboardCorners(img, pattern, DETECT_FLAGS)
        if found:
            criteria = (cv2.TERM_CRITERIA_EPS + cv2.TERM_CRITERIA_MAX_ITER, 30, 0.001)
            cv2.cornerSubPix(gray, corners, (11, 11), (-1, -1), criteria)
            return corners
    return None


# ── 主流程 ────────────────────────────────────────────────────────────

def process_session(session_dir, events_format='auto', show_preview=True, min_pairs=12):
    # 1. 找文件
    files = os.listdir(session_dir)
    events_path = None
    video_path = None
    meta_path = None
    for f in files:
        if f.endswith('.raw') or f.endswith('.dat'):
            events_path = os.path.join(session_dir, f)
        elif f.endswith('.mp4'):
            video_path = os.path.join(session_dir, f)
        elif f.endswith('.json') and 'meta' in f.lower():
            meta_path = os.path.join(session_dir, f)

    if not events_path:
        print("ERROR: no events file found in", session_dir)
        return
    if not video_path:
        print("ERROR: no video file found in", session_dir)
        return

    meta = {}
    if meta_path:
        with open(meta_path) as f:
            meta = json.load(f)
        print(f"Meta: {meta}")
    rgb_offset_ms = float(meta.get('rgb_offset_ms', 0))
    event_ts_at_start_us = int(meta.get('event_ts_at_start_us', 0))

    # 2. 加载事件
    if events_format == 'auto':
        events_format = 'metavision' if HAS_METAVISION else 'raw'
    if events_format == 'metavision':
        ev_x, ev_y, ev_t = load_events_metavision(events_path)
    else:
        ev_x, ev_y, ev_t = load_events_raw_evt3(events_path)

    # 3. 开 video
    cap = cv2.VideoCapture(video_path)
    fps = cap.get(cv2.CAP_PROP_FPS)
    nframes = int(cap.get(cv2.CAP_PROP_FRAME_COUNT))
    rgb_w = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH))
    rgb_h = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    print(f"Video: {nframes} frames @ {fps:.1f} fps, {rgb_w}x{rgb_h}")

    obj_pts_tpl = make_object_points()
    object_points_list = []
    event_corners_list = []
    rgb_corners_list = []

    win_us = 50_000  # ±50ms 事件窗口

    frame_idx = 0
    skipped_pose = 0
    while True:
        ret, frame = cap.read()
        if not ret:
            break
        frame_idx += 1

        # 视频帧时间戳（µs）→ 转换到事件相机时钟
        t_video_us = (frame_idx / fps) * 1_000_000
        t_event_us = int(event_ts_at_start_us + rgb_offset_ms * 1000 + t_video_us)

        rgb_gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        rgb_corners = detect_chessboard(rgb_gray)
        if rgb_corners is None:
            continue

        # 事件累积
        ev_frame = accumulate_events_window(
            ev_x, ev_y, ev_t,
            t_event_us - win_us, t_event_us + win_us,
            EVENT_W, EVENT_H)

        ev_corners = detect_chessboard(ev_frame)

        if show_preview:
            disp_ev = cv2.resize(ev_frame, (640, 360))
            disp_rgb = cv2.resize(rgb_gray, (640, int(640 * rgb_h / rgb_w)))
            disp_ev_color = cv2.cvtColor(disp_ev, cv2.COLOR_GRAY2BGR)
            if ev_corners is not None:
                ev_scaled = ev_corners.copy()
                ev_scaled[:, :, 0] *= 640 / EVENT_W
                ev_scaled[:, :, 1] *= 360 / EVENT_H
                cv2.drawChessboardCorners(disp_ev_color, (PATTERN_COLS, PATTERN_ROWS),
                                          ev_scaled, True)
            disp_rgb_color = cv2.cvtColor(disp_rgb, cv2.COLOR_GRAY2BGR)
            if rgb_corners is not None:
                rgb_scaled = rgb_corners.copy()
                rgb_scaled[:, :, 0] *= disp_rgb.shape[1] / rgb_w
                rgb_scaled[:, :, 1] *= disp_rgb.shape[0] / rgb_h
                cv2.drawChessboardCorners(disp_rgb_color, (PATTERN_COLS, PATTERN_ROWS),
                                          rgb_scaled, True)
            cv2.imshow('event', disp_ev_color)
            cv2.imshow('rgb', disp_rgb_color)
            key = cv2.waitKey(1)
            if key == ord('q'):
                break

        if ev_corners is None:
            skipped_pose += 1
            continue

        # 去重：与已收集姿态太近就跳过
        if len(rgb_corners_list) > 0:
            last = rgb_corners_list[-1]
            if np.mean(np.abs(rgb_corners - last)) < 30.0:
                continue

        print(f"frame {frame_idx}: ✓ both detected (#{len(rgb_corners_list)+1})")
        object_points_list.append(obj_pts_tpl)
        event_corners_list.append(ev_corners)
        rgb_corners_list.append(rgb_corners)

    cap.release()
    cv2.destroyAllWindows()

    print(f"\nCollected {len(rgb_corners_list)} valid pairs")
    print(f"Skipped {skipped_pose} frames where RGB OK but event detection failed")

    if len(rgb_corners_list) < min_pairs:
        print(f"ERROR: need at least {min_pairs} pairs")
        return

    # 4. 事件相机内参
    print("\n=== Calibrating EVENT camera intrinsics ===")
    ret_ev, K_ev, dist_ev, _, _ = cv2.calibrateCamera(
        object_points_list, event_corners_list, (EVENT_W, EVENT_H), None, None)
    print(f"RMS event = {ret_ev:.3f} px")
    print(f"K_event = \n{K_ev}")
    print(f"dist_event = {dist_ev.ravel()}")

    # 5. RGB 内参
    print("\n=== Calibrating RGB camera intrinsics ===")
    ret_rgb, K_rgb, dist_rgb, _, _ = cv2.calibrateCamera(
        object_points_list, rgb_corners_list, (rgb_w, rgb_h), None, None)
    print(f"RMS RGB = {ret_rgb:.3f} px")
    print(f"K_rgb = \n{K_rgb}")
    print(f"dist_rgb = {dist_rgb.ravel()}")

    # 6. 双目外参
    print("\n=== Stereo calibration (event ↔ RGB) ===")
    flags = cv2.CALIB_FIX_INTRINSIC
    ret_st, _, _, _, _, R, T, _, _ = cv2.stereoCalibrate(
        object_points_list, event_corners_list, rgb_corners_list,
        K_ev, dist_ev, K_rgb, dist_rgb,
        (EVENT_W, EVENT_H), flags=flags,
        criteria=(cv2.TERM_CRITERIA_EPS + cv2.TERM_CRITERIA_MAX_ITER, 50, 1e-6))
    print(f"RMS stereo = {ret_st:.3f} px")
    print(f"R = \n{R}")
    print(f"T (meters) = {T.ravel()}")

    # 7. 保存
    out = {
        'pattern_cols': PATTERN_COLS,
        'pattern_rows': PATTERN_ROWS,
        'square_size_m': SQUARE_SIZE,
        'num_pairs': len(rgb_corners_list),
        'rms_event_intrinsic_px': float(ret_ev),
        'rms_rgb_intrinsic_px':   float(ret_rgb),
        'rms_stereo_px':          float(ret_st),
        'K_event': K_ev.tolist(),
        'dist_event': dist_ev.ravel().tolist(),
        'K_rgb': K_rgb.tolist(),
        'dist_rgb': dist_rgb.ravel().tolist(),
        'R': R.tolist(),
        'T': T.ravel().tolist(),
        'event_size': [EVENT_W, EVENT_H],
        'rgb_size': [rgb_w, rgb_h],
    }
    out_path = os.path.join(session_dir, 'calibration_result.json')
    with open(out_path, 'w') as f:
        json.dump(out, f, indent=2)
    print(f"\n✅ Saved to {out_path}")


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--session', required=True, help='Path to recording session directory')
    parser.add_argument('--events-format', default='auto', choices=['auto', 'metavision', 'raw'])
    parser.add_argument('--no-preview', action='store_true', help='Skip cv2 preview windows')
    parser.add_argument('--min-pairs', type=int, default=12)
    args = parser.parse_args()

    process_session(args.session,
                    events_format=args.events_format,
                    show_preview=not args.no_preview,
                    min_pairs=args.min_pairs)
