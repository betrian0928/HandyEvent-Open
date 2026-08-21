"""
Generate Charuco calibration board PNG.

Board parameters MUST match the Android-side detector exactly:
- Dictionary: DICT_4X4_50
- Squares X: 5, Squares Y: 7  (=> 4×6 = 24 charuco corners)
- Square length: 0.04 m (40mm — physical size when printed at full screen)
- Marker length: 0.03 m (30mm, 0.75 ratio)

Output: charuco_board.png in same directory.
"""
import cv2
import numpy as np

# ── Board config — keep in sync with CalibrationManager.kt ────────────────
SQUARES_X = 5
SQUARES_Y = 7
SQUARE_LEN = 0.04      # 40mm, only matters for solveCharucoIntrinsic
MARKER_LEN = 0.03      # 30mm (must be < SQUARE_LEN)
DICT_ID = cv2.aruco.DICT_4X4_50

# Output image dimensions (for display)
IMG_W = 1000
IMG_H = 1400           # keep aspect ratio matching 5:7

# ── Generate ──────────────────────────────────────────────────────────────
aruco_dict = cv2.aruco.getPredefinedDictionary(DICT_ID)
board = cv2.aruco.CharucoBoard(
    (SQUARES_X, SQUARES_Y), SQUARE_LEN, MARKER_LEN, aruco_dict
)

img = board.generateImage((IMG_W, IMG_H), marginSize=20, borderBits=1)
cv2.imwrite("charuco_board.png", img)
print(f"Generated charuco_board.png ({IMG_W}×{IMG_H})")
print(f"Squares: {SQUARES_X}×{SQUARES_Y}")
print(f"Charuco corners (internal): {SQUARES_X-1}×{SQUARES_Y-1} = {(SQUARES_X-1)*(SQUARES_Y-1)}")
print(f"Markers per board: {(SQUARES_X*SQUARES_Y)//2}")
print(f"Dictionary: DICT_4X4_50 (50 markers, 4×4 bits)")
