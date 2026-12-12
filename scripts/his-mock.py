#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
HIS EMR 检查清单本地替身（Flask mock）—— Task 27 Phase 4 集成。

启动：
    export HIS_MOCK_PORT=5000
    python3 scripts/his-mock.py

接口契约：
    GET /api/emr/exam/list?algorithm_id=&since=&until=
    Authorization: Bearer <placeholder-his-token>
    -> 200 application/json
       [{"exam_id","report_id","device_master_key","performed_at","ai_reconstruct_flag"}, ...]

数据：
    全部脱敏占位（无真实患者/真实住院号/真实身份证号）。仅作为 HisAdapter 的本地协议替身。
    生产环境 HIS_BASE_URL 应指向真实 HIS EMR 内部接口，本脚本**只**用于
    mvn test 之外的端到端集成（./scripts/run-lineage-demo.sh / Phase 4 集成测试）。

终止：
    Ctrl-C。开发机或 CI 启动后用 kill $(lsof -ti:5000) 关闭。
"""
from __future__ import annotations

import json
import os
import sys
from flask import Flask, request, jsonify

app = Flask(__name__)

# 3 条脱敏样例 —— 与 spec.md 的"lineage 报告真实证据"3 件样例 1:1 对齐
MOCK_EXAMS = [
    {
        "exam_id": "exam-ct-lung-2026-0001",
        "report_id": "rep-ct-lung-2026-0001",
        "device_master_key": "CT-CT01-A100",
        "performed_at": "2026-09-25T08:32:11+08:00",
        "ai_reconstruct_flag": True,
    },
    {
        "exam_id": "exam-ct-lung-2026-0002",
        "report_id": "rep-ct-lung-2026-0002",
        "device_master_key": "CT-CT01-A100",
        "performed_at": "2026-09-26T10:14:50+08:00",
        "ai_reconstruct_flag": True,
    },
    {
        "exam_id": "exam-ct-coronary-2026-0007",
        "report_id": "rep-ct-coronary-2026-0007",
        "device_master_key": "CT-CT02-A200",
        "performed_at": "2026-09-28T15:01:22+08:00",
        "ai_reconstruct_flag": False,
    },
]


@app.route("/api/emr/exam/list", methods=["GET"])
def list_exams():
    algorithm_id = request.args.get("algorithm_id", "").strip()
    since = request.args.get("since", "").strip()
    until = request.args.get("until", "").strip()

    # 过滤 algorithm_id（脱敏样例只有 2 种：CT 肺结节 v2 / CT 冠脉 v1）
    rows = [r for r in MOCK_EXAMS
            if (not algorithm_id) or _match_algorithm(r, algorithm_id)]

    # 时间窗过滤（极简：截取 performed_at 前 10 位作日期比较）
    if since:
        rows = [r for r in rows if r["performed_at"][:10] >= since]
    if until:
        rows = [r for r in rows if r["performed_at"][:10] <= until]

    return jsonify(rows), 200


def _match_algorithm(row, algorithm_id):
    # exam-ct-lung-* → algo-ct-lung-nodule-v2；exam-ct-coronary-* → algo-ct-coronary-cta-v1
    if "lung" in row["exam_id"]:
        return algorithm_id == "algo-ct-lung-nodule-v2"
    if "coronary" in row["exam_id"]:
        return algorithm_id == "algo-ct-coronary-cta-v1"
    return False


@app.route("/healthz", methods=["GET"])
def healthz():
    return jsonify({"status": "ok", "rows": len(MOCK_EXAMS)}), 200


if __name__ == "__main__":
    port = int(os.environ.get("HIS_MOCK_PORT", "5000"))
    # 仅监听 127.0.0.1，避免无意暴露到外网
    app.run(host="127.0.0.1", port=port, debug=False, use_reloader=False)
    sys.exit(0)
