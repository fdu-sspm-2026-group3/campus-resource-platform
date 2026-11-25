#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成架构图与业务流程图（PNG），输出到 images/。

数据来源（全部可核查，不靠记忆）：
  - 契约操作数：contracts/*.yaml 的 path + method
  - 已实现端点：services/*/src/main/java 的 @*Mapping
  - 表结构：services/*/src/main/resources/db/migration/*.sql
  - 需求状态：docs/00-需求基线与验收清单.md
  - 端口与库名：infra/compose/docker-compose.base.yml / dev.yml

用法：python scripts/gen-diagrams.py
依赖：matplotlib，中文字体 Microsoft YaHei（Windows 自带）

★ 布局约定：所有图共用一套"头部预留"——标题占 95~100，副标题占 90~94，
  内容区一律从 88 以下开始。这样改标题长度不会压住图形。
"""

import os
import re
import sys
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.patches import FancyBboxPatch, FancyArrowPatch, Rectangle
from matplotlib.lines import Line2D

# 控制台是 GBK，直接输出中文文件名会乱码；统一用 UTF-8 或只打印 ASCII
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

# ------------------------------------------------------------------------------
# 配色：dataviz 参考调色板前三个分类槽位（相邻对 CVD 校验通过）
# 分组归属是固定映射，同一组在每张图里颜色一致
# ------------------------------------------------------------------------------
G1 = "#2a78d6"   # blue   —— G1：m1-seat / d-space
G2 = "#eb6834"   # orange —— G2：d-identity / m2-room
G3 = "#1baf7a"   # aqua   —— G3：m3-ticket / d-notify
INK = "#0b0b0b"
INK2 = "#52514e"
MUTED = "#8a8983"
SURFACE = "#fcfcfb"
RULE = "#d8d7d2"
TRACK = "#e6e5e0"

GOOD = "#0ca30c"
WARN = "#fab219"
SERIOUS = "#ec835a"
CRIT = "#d03b3b"

plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False

OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "images")
os.makedirs(OUT, exist_ok=True)

# 头部预留常量
TITLE_Y = 98.5
SUB_Y = 93.0
CONTENT_TOP = 87.0


# ------------------------------------------------------------------------------
# 绘图原语
# ------------------------------------------------------------------------------
def canvas(w=13.0, h=8.5):
    fig, ax = plt.subplots(figsize=(w, h), facecolor=SURFACE)
    ax.set_facecolor(SURFACE)
    ax.set_xlim(0, 100)
    ax.set_ylim(0, 100)
    ax.axis("off")
    fig.subplots_adjust(left=0.01, right=0.99, top=0.99, bottom=0.01)
    return fig, ax


def fit_font(text, base, width_units, char_units=1.55):
    """按盒子宽度粗略折算出可用字号，避免长英文单词溢出边框。"""
    longest = max((len(line) for line in text.split("\n")), default=1)
    # 中文按 1 字宽计、英文约 0.55 字宽，取保守值
    est = longest * 0.62
    limit = width_units / est * 1.05 if est else base
    return min(base, max(6.6, limit * 1.5))


def box(ax, x, y, w, h, text, fc="white", ec=RULE, tc=INK, fs=9.5, bold=False,
        r=1.0, lw=1.3, ls="-", z=2, auto_fit=True, pad=0.88):
    ax.add_patch(FancyBboxPatch((x, y), w, h,
                                boxstyle=f"round,pad=0,rounding_size={r}",
                                linewidth=lw, edgecolor=ec, facecolor=fc,
                                linestyle=ls, zorder=z))
    size = fit_font(text, fs, w * pad) if auto_fit else fs
    ax.text(x + w / 2, y + h / 2, text, ha="center", va="center",
            color=tc, fontsize=size, zorder=z + 1,
            fontweight="bold" if bold else "normal", linespacing=1.5)
    return


def arrow(ax, p1, p2, color=INK2, lw=1.4, ls="-", rad=0.0, z=1, ms=10):
    ax.add_patch(FancyArrowPatch(p1, p2, arrowstyle="-|>",
                                 connectionstyle=f"arc3,rad={rad}",
                                 mutation_scale=ms, linewidth=lw, color=color,
                                 linestyle=ls, shrinkA=2, shrinkB=2, zorder=z))


def title(ax, main, sub=None):
    ax.text(2, TITLE_Y, main, ha="left", va="top", color=INK, fontsize=17,
            fontweight="bold", zorder=10)
    if sub:
        ax.text(2, SUB_Y, sub, ha="left", va="top", color=INK2, fontsize=10.2,
                zorder=10)


def caption(ax, text, y=2.2):
    ax.text(2, y, text, ha="left", va="bottom", color=MUTED, fontsize=8.4,
            zorder=10, linespacing=1.7)


def legend_groups(ax, x, y):
    items = [(G1, "G1  座位预约 / 教室主数据"),
             (G2, "G2  整教室 / 公共层"),
             (G3, "G3  维修 / 通知")]
    for i, (c, t) in enumerate(items):
        ax.add_patch(Rectangle((x + i * 27, y), 2.6, 2.4, facecolor=c,
                               edgecolor="none", zorder=5))
        ax.text(x + i * 27 + 4.2, y + 1.2, t, va="center", ha="left",
                fontsize=9, color=INK2, zorder=5)


def save(fig, name):
    path = os.path.join(OUT, name)
    fig.savefig(path, dpi=170, facecolor=SURFACE, bbox_inches="tight",
                pad_inches=0.3)
    plt.close(fig)
    print("  wrote", name)


# ==============================================================================
# 图 1 —— 系统架构（部署视图）
# ==============================================================================
def fig_architecture():
    fig, ax = canvas(13.6, 9.4)
    title(ax, "校园资源服务平台 · 系统架构（部署视图）",
          "6 个 Spring Boot 服务 + 1 个 Vue 前端 + 单实例 PostgreSQL（每服务独立库，禁止跨库访问）")

    # 浏览器
    box(ax, 26, 76, 48, 8.5,
        "浏览器\n学生端 /student/* 5 页　·　管理端 /admin/* 5 页",
        fc="#f2f1ed", ec=RULE, fs=10.2)
    arrow(ax, (50, 76), (50, 71.6), color=MUTED)

    # nginx
    box(ax, 16, 61, 68, 10.2,
        "web　·　nginx + Vue 3 SPA　·　:18080\n"
        "静态资源 + 按路径前缀反向代理（proxy_pass 不带 URI，路径原样转发）",
        fc="white", ec=INK2, fs=9.8, lw=1.6)

    svcs = [
        ("m1-seat", ":18081", "G1", G1, "/api/m1/v1", "座位预约"),
        ("m2-room", ":18082", "G2", G2, "/api/m2/v1", "整教室预约"),
        ("m3-ticket", ":18083", "G3", G3, "/api/m3/v1", "物业报修"),
        ("d-identity", ":18084", "G2", G2, "/api/d/identity/v1", "身份/配置"),
        ("d-space", ":18085", "G1", G1, "/api/d/space/v1", "教室主数据"),
        ("d-notify", ":18086", "G3", G3, "/api/d/notify/v1", "消息通知"),
    ]
    dbs = ["db_m1_dev", "db_m2_dev", "db_m3_dev",
           "db_d_identity_dev", "db_d_space_dev", "db_d_notify_dev"]

    x0, w, gap = 1.5, 14.8, 1.8
    ys, hs = 40.0, 12.5
    bus_y = 56.5

    # nginx → 总线
    arrow(ax, (50, 61), (50, bus_y), color=MUTED, lw=1.2)
    ax.add_line(Line2D([x0 + w / 2, x0 + 5 * (w + gap) + w / 2], [bus_y, bus_y],
                       color=MUTED, lw=1.2, zorder=1))

    for i, (name, port, grp, col, prefix, role) in enumerate(svcs):
        x = x0 + i * (w + gap)
        box(ax, x, ys, w, hs, f"{name}\n{port} · {grp}\n{role}",
            fc="white", ec=col, lw=2.0, fs=9.4)
        ax.text(x + w / 2, ys + hs / 2 - 4.6, prefix, ha="center", va="center",
                fontsize=6.6, color=MUTED, zorder=5)
        arrow(ax, (x + w / 2, bus_y), (x + w / 2, ys + hs + 0.6),
              color=MUTED, lw=1.1, ms=8)
        arrow(ax, (x + w / 2, ys), (x + w / 2, 29.6), color=MUTED, lw=1.1, ms=8)
        box(ax, x, 23.5, w, 6.0, dbs[i], fc="#f2f1ed", ec=RULE, fs=7.6, r=0.6)

    box(ax, 1.5, 13.5, 97, 6.8,
        "PostgreSQL 16　·　:15432　·　单实例多库　·　每服务一个所有权单元"
        "（R-05：服务之间只能走 HTTP，禁止跨库访问）",
        fc="#f2f1ed", ec=INK2, fs=9.2, lw=1.4)

    legend_groups(ax, 1.5, 5.6)
    caption(ax, "环境隔离：dev / test / prod 三套，端口段 1xxxx / 2xxxx / 3xxxx，库名以 _dev / _test / _prod 结尾。", y=0.6)
    save(fig, "01-系统架构图.png")


# ==============================================================================
# 图 2 —— 跨服务调用关系
# ==============================================================================
def fig_calls():
    fig, ax = canvas(12.6, 8.8)
    title(ax, "跨服务调用关系",
          "实线 = 调用方与被调方都已实现；虚线 = 被调方已就绪、调用方尚未编写")

    W, H = 21, 10
    P = {"d-identity": (39.5, 72), "d-space": (2, 52), "d-notify": (77, 52),
         "m1-seat": (39.5, 34), "m2-room": (13, 8), "m3-ticket": (66, 8)}
    meta = {
        "d-identity": ("d-identity", "JWT 签发 · JWKS · 配置 · 权限", G2),
        "d-space":    ("d-space", "教室 / 座位 / 开放时段", G1),
        "d-notify":   ("d-notify", "消息投递", G3),
        "m1-seat":    ("m1-seat", "座位可约性的唯一判定者", G1),
        "m2-room":    ("m2-room", "整教室申请与审批", G2),
        "m3-ticket":  ("m3-ticket", "报修工单状态机", G3),
    }
    for k, (x, y) in P.items():
        n, role, col = meta[k]
        box(ax, x, y, W, H, f"{n}\n{role}", fc="white", ec=col, lw=2.0, fs=9.2)

    def mid(k, side):
        x, y = P[k]
        return {"t": (x + W / 2, y + H), "b": (x + W / 2, y),
                "l": (x, y + H / 2), "r": (x + W, y + H / 2)}[side]

    # 实线（M1 出站，三处已实现）
    arrow(ax, mid("m1-seat", "l"), (P["d-space"][0] + W, P["d-space"][1] + 3),
          color=G1, lw=1.8, rad=0.14)
    ax.text(20.0, 41.5, "教室 / 座位 / 开放时段", fontsize=8.2, color=G1,
            ha="left", va="center")

    arrow(ax, (P["m1-seat"][0] + 5, P["m1-seat"][1] + H),
          (P["d-identity"][0] + 7, P["d-identity"][1]), color=G2, lw=1.8, rad=0.08)
    ax.text(47.5, 50.0, "GET /configs/{key}", fontsize=8.2, color=G2, ha="left")

    arrow(ax, (P["m1-seat"][0] + W, P["m1-seat"][1] + 3),
          (P["d-notify"][0], P["d-notify"][1] + 3), color=G3, lw=1.8, rad=-0.14)
    ax.text(63.5, 41.5, "POST /messages", fontsize=8.2, color=G3, ha="left")

    # 虚线（M2 / M3 出站，调用方未实现）
    arrow(ax, (P["m2-room"][0] + W - 1, P["m2-room"][1] + H),
          (P["m1-seat"][0] + 4, P["m1-seat"][1]), color=MUTED, lw=1.6,
          ls=(0, (5, 3)))
    ax.text(12.0, 27.0, "GET /availability-check", fontsize=8.2, color=INK2, ha="left")
    ax.text(12.0, 23.4, "POST /room-blocks:block / :release", fontsize=8.2,
            color=INK2, ha="left")

    arrow(ax, (P["m3-ticket"][0] + 1, P["m3-ticket"][1] + H),
          (P["m1-seat"][0] + W - 4, P["m1-seat"][1]), color=MUTED, lw=1.6,
          ls=(0, (5, 3)), rad=-0.10)
    ax.text(62.0, 27.0, "POST /room-blocks:block / :release", fontsize=8.2,
            color=INK2, ha="left")

    # 说明
    ax.text(2, 88.5, "M2 / M3 都不存教室数据，也不自行判断座位是否可约；\n"
                     "一切「能不能约」的结论由 m1-seat 给出。",
            fontsize=8.8, color=INK2, ha="left", va="top", linespacing=1.8)
    ax.text(64, 88.5, "所有服务启动时拉取 JWKS 并缓存 10 分钟，\n"
                      "之后在本地用公钥验签，不回头问 d-identity。",
            fontsize=8.8, color=INK2, ha="left", va="top", linespacing=1.8)

    # 图例
    ax.add_line(Line2D([3, 11], [3.2, 3.2], color=G1, lw=1.8))
    ax.text(12.5, 3.2, "已实现", va="center", fontsize=9, color=INK2)
    ax.add_line(Line2D([25, 33], [3.2, 3.2], color=MUTED, lw=1.6, ls=(0, (5, 3))))
    ax.text(34.5, 3.2, "调用方未编写", va="center", fontsize=9, color=INK2)
    save(fig, "02-跨服务调用图.png")


# ==============================================================================
# 图 3 —— 数据流（登录 → 查座位 → 预约）
# ==============================================================================
def fig_dataflow():
    fig, ax = canvas(13.4, 10.6)
    title(ax, "数据流向 · 登录 → 查座位 → 预约",
          "标出数据在哪一步真正落库、哪一步只是跨服务读")

    # 最后一列必须落在 100 - 半宽 之内，否则泳道框右侧会被画布裁掉
    lanes = [("浏览器", 10, "#f2f1ed"), ("m1-seat", 34, G1),
             ("d-space", 55, G1), ("d-identity", 74, G2),
             ("PostgreSQL", 91, INK2)]
    top, bot = 76.0, 9.0
    for name, x, col in lanes:
        box(ax, x - 7.5, top, 15, 5.2, name, fc="white", ec=col, lw=1.8, fs=9.2)
        ax.add_line(Line2D([x, x], [top, bot], color=RULE, lw=1.2,
                           ls=(0, (4, 4)), zorder=0))

    LX = {n: x for n, x, _ in lanes}

    def step(y, a, b, label, color=INK2, fs=8.4):
        arrow(ax, (LX[a], y), (LX[b], y), color=color, lw=1.6, ms=11)
        ax.text((LX[a] + LX[b]) / 2, y + 1.8, label, ha="center", va="bottom",
                fontsize=fs, color=color, linespacing=1.4,
                bbox=dict(boxstyle="round,pad=0.26", fc=SURFACE, ec="none"))

    def note(y, text, fs=8.2):
        ax.text(50, y, text, ha="center", va="center", fontsize=fs, color=INK2,
                bbox=dict(boxstyle="round,pad=0.42", fc="white", ec=RULE, lw=0.9))

    # ① 登录
    ax.text(1.5, 70.6, "①  登录", fontsize=11.5, color=INK, fontweight="bold",
            va="center")
    step(68.5, "浏览器", "d-identity", "POST /auth/login", G2)
    step(63.0, "d-identity", "PostgreSQL",
         "查 app_user 验 BCrypt，读 user_role → role_permission", MUTED, fs=7.8)
    step(57.0, "d-identity", "浏览器",
         "200 + JWT（RS256）sub / roles / permissions / departmentId", G2, fs=7.8)
    note(51.5, "先验密码再读回执：改密后旧的幂等键自动失效；未知用户与密码错误返回同一错误码")

    # ② 查座位
    ax.text(1.5, 46.6, "②  查可约座位", fontsize=11.5, color=INK, fontweight="bold",
            va="center")
    step(44.5, "浏览器", "m1-seat", "GET /rooms/{id}/available-seats", G1)
    step(39.0, "m1-seat", "d-space", "GET /rooms/{id}/seats + /open-windows", G1, fs=7.9)
    step(33.5, "m1-seat", "PostgreSQL", "读 seat_reservation 已占用时段", MUTED, fs=7.9)
    step(28.0, "m1-seat", "浏览器", "200 + 可约座位列表", G1)
    note(22.8, "验签在本地完成（公钥来自启动时拉取的 JWKS），这一跳不产生网络往返")

    # ③ 预约
    ax.text(1.5, 18.0, "③  创建预约", fontsize=11.5, color=INK, fontweight="bold",
            va="center")
    step(16.0, "浏览器", "m1-seat", "POST /reservations  +  Idempotency-Key", G1)
    step(11.0, "m1-seat", "d-identity", "GET /configs/m1.booking.max-hours", G2, fs=7.9)
    ax.text(50, 7.4, "以上校验与跨服务读取都在事务外：上游抖动时不会占着数据库锁",
            ha="center", va="center", fontsize=8.0, color=INK2)

    # 事务内框（右下）
    ax.add_patch(FancyBboxPatch((22, 0.8), 75, 4.6,
                                boxstyle="round,pad=0,rounding_size=0.7",
                                fc="#eef6ec", ec=GOOD, lw=1.5, zorder=3))
    ax.text(59.5, 3.1,
            "事务内：lockRequest → lockRoom → 重读状态 → 同一判定器重判 → INSERT 预约 / 日志 / 回执 → 201",
            ha="center", va="center", fontsize=8.0, color=INK, zorder=4)
    save(fig, "03-数据流向图.png")


# ==============================================================================
# 图 4 —— M1 自习座位预约业务流程
# ==============================================================================
def fig_flow_m1():
    fig, ax = canvas(13.0, 9.6)
    title(ax, "业务流程 · M1 自习座位预约",
          "学生侧主链路（已可端到端演示）与未签到自动违约分支")

    steps = [
        ("学生登录", "拿 JWT，权限码 SEAT_BOOK", G2),
        ("筛选座位", "教室 / 时段 / 插座 / 楼层 / 容量", G1),
        ("选择时段", "整点开始、整数小时、≤ 配置上限（默认 4h）", G1),
        ("提交预约", "Idempotency-Key 保证重试不重复下单", G1),
        ("校验冲突", "重叠 409 SEAT_ALREADY_TAKEN　·　阻断 409 SEAT_BLOCKED_BY_ROOM", G1),
        ("预约成功", "RESERVED + checkinDeadline", GOOD),
        ("录入签到码", "编码与教室绑定，跨教室 409", G1),
        ("CHECKED_IN", "正常使用座位", GOOD),
    ]
    y, hgt, gapv = 78.0, 7.0, 9.6
    for i, (name, desc, col) in enumerate(steps):
        box(ax, 4, y, 50, hgt, f"{name}\n{desc}", fc="white", ec=col, lw=1.7, fs=9.0)
        if i < len(steps) - 1:
            arrow(ax, (29, y), (29, y - (gapv - hgt)), color=MUTED, lw=1.4)
        y -= gapv

    # 异常分支
    ax.text(64, 78.0, "异常分支", fontsize=11, color=INK, fontweight="bold")
    box(ax, 60, 55.0, 37, 18.0,
        "超时未签到（阈值取自配置）\n\n"
        "① 状态 → VIOLATED\n"
        "② 座位立即释放\n"
        "③ 违约次数 +1（唯一约束保证只记一次）\n"
        "④ 写 outbox → 通知",
        fc="#fdf0ee", ec=CRIT, lw=1.7, fs=9.0, tc=INK)
    arrow(ax, (54, 59.0), (60, 62.5), color=CRIT, lw=1.8)
    ax.text(56.6, 63.6, "15 分钟", fontsize=8.2, color=CRIT, ha="center")

    box(ax, 60, 34.0, 37, 17.0,
        "后台定时器（无请求驱动）\n\n"
        "seatExpiryWorker 扫描到期预约\n"
        "seatViolationNotifier 投递通知\n"
        "失败进本地待发队列，按退避重试",
        fc="#f7f6f2", ec=INK2, lw=1.4, fs=9.0)
    arrow(ax, (78.5, 55.0), (78.5, 51.0), color=INK2, lw=1.4)

    box(ax, 60, 10.0, 37, 19.0,
        "当前状态\n\n"
        "已实现：可约座位、创建预约、签到、签到码、\n"
        "可用性预校验、教室阻断/释放、座位状态追溯\n\n"
        "未实现：自习室列表、预约列表/详情/取消/复用、\n"
        "违约查询、运营统计；前端页面仍是占位",
        fc="#f7f6f2", ec=RULE, fs=8.5, tc=INK2)

    caption(ax, "后台定时器不依赖任何用户请求：即使没人操作，到期未签到的预约也会被扫描到并处理。", y=1.6)
    save(fig, "04-业务流程图-M1座位预约.png")


# ==============================================================================
# 图 5 —— M2 整教室预约业务流程
# ==============================================================================
def fig_flow_m2():
    fig, ax = canvas(13.2, 9.0)
    title(ax, "业务流程 · M2 整教室预约与审批",
          "多级审批链可配置；审批通过后调用 M1 的 room-blocks:block 把教室从可约列表下架")

    chain = ["提交申请", "权限校验\nROOM_BOOKING_SUBMIT", "冲突预校验\n调 M1 /availability-check",
             "PENDING_L1", "PENDING_L2…", "APPROVED"]
    x, w, gap = 1.5, 14.6, 2.2
    for i, t in enumerate(chain):
        col = GOOD if t == "APPROVED" else G2
        box(ax, x, 62, w, 12.0, t, fc="white", ec=col, lw=1.7, fs=8.8)
        if i < len(chain) - 1:
            arrow(ax, (x + w, 68.0), (x + w + gap, 68.0), color=MUTED, lw=1.4)
        x += w + gap

    # 通过 → block
    box(ax, 62, 40, 36.5, 13.0,
        "POST /room-blocks:block\n教室该时段不可再被预约",
        fc="#eef6ec", ec=GOOD, lw=1.7, fs=8.8)
    arrow(ax, (88, 62), (88, 53.0), color=GOOD, lw=1.6)
    ax.text(86.4, 57.5, "终审通过", fontsize=8.2, color=GOOD, ha="right", va="center")

    # 驳回
    box(ax, 24, 40, 34, 13.0,
        "REJECTED（理由 ≥ 5 字）\n按设计要求需回滚 M1，\n但 v1 契约里这一分支不可达",
        fc="#fdf0ee", ec=SERIOUS, lw=1.7, fs=8.6)
    arrow(ax, (46, 62), (42, 53.0), color=SERIOUS, lw=1.6, rad=0.14)

    # 超时
    box(ax, 1.5, 40, 19, 13.0,
        "EXPIRED\n任一级超时自动撤销\n（时长按级配置）",
        fc="#fff8e8", ec=WARN, lw=1.7, fs=8.6)
    arrow(ax, (16, 62), (13, 53.0), color=WARN, lw=1.6, rad=-0.14)

    # 现状
    box(ax, 1.5, 8.0, 97, 26.0,
        "当前状态：0 / 7 个契约操作已实现\n\n"
        "已具备：V1__booking_approval.sql 的 room_booking / approval_node / approval_record 三张表；\n"
        "　　　　ADR-0002 定义了可配置审批链模型；状态约束 PENDING_Ln 与 current_level 有联合校验。\n"
        "缺失：m2-room 没有任何 Controller，整条链路无法被调用。",
        fc="#f7f6f2", ec=RULE, fs=9.2, tc=INK2, r=0.8)

    caption(ax, "已知设计缺陷：审批通过时才 block，那么驳回时本来就没有占用可释放 —— 回滚分支在 v1 时序下不可达。", y=1.6)
    save(fig, "05-业务流程图-M2整教室预约.png")


# ==============================================================================
# 图 6 —— M3 报修工单业务流
# ==============================================================================
def fig_flow_m3():
    fig, ax = canvas(13.0, 9.0)
    title(ax, "业务流程 · M3 物业报修工单",
          "6 个状态 6 个动作；契约 12 个操作全部有入口（12/12），写回与通知共用 outbox 通道")

    states = [
        ("REPORTED", "学生上报故障\n位置 / 类别 / 描述 / 图片", G3),
        ("DISPATCHED", "DISPATCH　派单给维修人", G3),
        ("IN_REPAIR", "START　开始维修 → block 座位", SERIOUS),
        ("COMPLETED", "COMPLETE　完工", G3),
        ("ACCEPTED", "ACCEPT　学生验收 → release 座位", GOOD),
    ]
    y, hgt, gapv = 76.0, 9.5, 13.0
    for i, (name, desc, col) in enumerate(states):
        box(ax, 3, y, 44, hgt, f"{name}\n{desc}", fc="white", ec=col, lw=1.8, fs=9.0)
        if i < len(states) - 1:
            arrow(ax, (25, y), (25, y - (gapv - hgt)), color=MUTED, lw=1.5)
        y -= gapv

    # 旁路
    box(ax, 55, 62, 41, 9.5, "CANCELLED　发起人撤回", fc="#f7f6f2", ec=MUTED,
        lw=1.4, fs=8.6)
    arrow(ax, (47, 80.6), (55, 66.8), color=MUTED, lw=1.3, rad=0.1)
    box(ax, 55, 49, 41, 9.5, "REJECTED　维修人无法处理", fc="#f7f6f2", ec=MUTED,
        lw=1.4, fs=8.6)
    arrow(ax, (47, 67.6), (55, 53.8), color=MUTED, lw=1.3, rad=0.1)

    # 与 M1 交互
    box(ax, 55, 26, 41, 19,
        "与 M1 的写回（两侧代码均已实现）\n\n"
        "IN_REPAIR　→　POST /room-blocks:block\n"
        "　　　　　　　时间范围 null = 无限期下架\n\n"
        "ACCEPTED　→　POST /room-blocks:release\n"
        "　　　　　　　只释放本工单造成的阻断",
        fc="#eef6ec", ec=GOOD, lw=1.6, fs=8.6)

    box(ax, 55, 6.5, 41, 15.0,
        "当前状态：12 / 12 个契约操作已实现\n\n"
        "已具备：状态机 + 6 个迁移 + 4 张表 + 121 个测试\n"
        "缺失：真实 M1 联调（服务身份）、TICKET_MANAGE 未登记、\n"
        "　　　维修人员与验收结果通知缺模板码",
        fc="#f7f6f2", ec=RULE, fs=8.6, tc=INK2)

    caption(ax, "6 个状态、6 个动作：DISPATCH / CANCEL / START / COMPLETE / ACCEPT / REJECT；"
                "非法迁移抛 IllegalStateTransitionException。", y=1.6)
    save(fig, "06-业务流程图-M3报修工单.png")


# ==============================================================================
# 图 7 —— 开发进度（契约 vs 实现）
# ==============================================================================
def fig_progress():
    fig, ax = canvas(12.8, 7.6)
    title(ax, "开发进度 · 契约操作 vs 已实现",
          "只统计「HTTP 端点真实存在」的操作；口径同 docs/14 §7（M1 与 M3 已重核，其余为 2026-11-06 快照）")

    # 头条数字单独放，不放进条形图 —— 64 与 42 不同量级，共用轴会毁掉比例
    ax.text(2, 84.0, "42", fontsize=34, color=INK, fontweight="bold", va="top")
    ax.text(13.5, 80.6, "/ 64  个契约操作已实现", fontsize=12, color=INK2, va="center")
    ax.text(13.5, 76.2, "占 66%　·　仅 m2-room 仍为 0（只有建表）",
            fontsize=9.6, color=MUTED, va="center")

    svcs = [("m1-seat", 16, 16, G1), ("d-space", 11, 5, G1),
            ("d-identity", 9, 5, G2), ("d-notify", 9, 4, G3),
            ("m2-room", 7, 0, G2), ("m3-ticket", 12, 12, G3)]
    svcs = sorted(svcs, key=lambda s: (-s[2] / s[1], s[0]))

    left, right = 22.0, 84.0
    maxv = 16
    scale = (right - left) / maxv
    y0, bh, step = 18.0, 5.6, 9.4

    ax.add_line(Line2D([left, left], [y0 - 3, y0 + len(svcs) * step], color=RULE, lw=1.2))

    for i, (name, total, done, col) in enumerate(svcs):
        y = y0 + i * step
        ax.text(left - 2.0, y + bh / 2, name, ha="right", va="center",
                fontsize=9.8, color=INK)
        ax.add_patch(FancyBboxPatch((left, y), total * scale, bh,
                                    boxstyle="round,pad=0,rounding_size=0.9",
                                    fc=TRACK, ec="none", zorder=2))
        if done:
            ax.add_patch(FancyBboxPatch((left, y), done * scale, bh,
                                        boxstyle="round,pad=0,rounding_size=0.9",
                                        fc=col, ec="none", zorder=3))
        ax.text(left + total * scale + 1.6, y + bh / 2, f"{done} / {total}",
                va="center", ha="left", fontsize=9.6, color=INK)

    # 图例：条形是按分组着色的，不能用单色块代表"已实现"。
    # 用两段式示意块（彩色段 + 灰色段）表达"彩色 = 已实现 / 灰色 = 尚未实现"。
    lx, ly = left, 6.4
    ax.add_patch(FancyBboxPatch((lx, ly), 3.2, 3.2,
                                boxstyle="round,pad=0,rounding_size=0.6",
                                fc=G1, ec="none"))
    ax.add_patch(FancyBboxPatch((lx + 3.2, ly), 3.2, 3.2,
                                boxstyle="round,pad=0,rounding_size=0.6",
                                fc=TRACK, ec="none"))
    ax.text(lx + 8.0, ly + 1.6,
            "彩色段 = 已实现（颜色代表所属小组）　　灰色段 = 契约已登记、尚未实现",
            va="center", fontsize=9, color=INK2)

    caption(ax, "m3-ticket 121 个用例为本轮实测；其余服务用例数保留 2026-11-06 快照，"
                "合计约 306 个（d-identity 42 / d-space 23 / d-notify 9 / m1-seat 110 / m2-room 1 / m3-ticket 121）。", y=1.6)
    save(fig, "07-开发进度-契约与实现.png")


# ==============================================================================
# 图 8 —— 需求状态分布
#
# 数字必须现算：图注写的是"按状态列首次出现的关键词独占归类"，那就要有唯一实现，
# 否则同一份文档会出现两个数（图上一个、check-traceability 一个），
# 评审时第一个问题就是"哪个准"。
# ==============================================================================
REQ_ID = re.compile(r"REQ-[A-Z]+[0-9]*-\d{3}")
STATUS_KEYS = ["已完成", "待验证", "进行中", "未开始", "未启动"]


def req_status_buckets():
    """读 docs/00 的需求表，按状态列首个命中关键词独占归类，返回 {关键词或"其他": 条数}。"""
    path = os.path.join(os.path.dirname(OUT), "docs", "00-需求基线与验收清单.md")
    counts = {key: 0 for key in STATUS_KEYS}
    counts["其他"] = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            if not line.strip().startswith("|"):
                continue
            cells = [c.strip() for c in line.strip().strip("|").split("|")]
            if not cells or not REQ_ID.fullmatch(cells[0]):
                continue
            status = cells[-1]
            best, pos = "其他", len(status) + 1
            for key in STATUS_KEYS:
                i = status.find(key)
                if i != -1 and i < pos:
                    best, pos = key, i
            counts[best] += 1
    return counts


def fig_req_status():
    counts = req_status_buckets()
    total_rows = sum(counts.values())

    # 画布比图 6/7 略高：底部图注是 3 行，压到 6.4in 会盖住最后一条图例
    fig, ax = canvas(12.4, 7.2)
    title(ax, f"需求状态分布（{total_rows} 条明细）",
          "只按仓库内可核查的事实判定：迁移脚本、Controller 路径、req_* 测试、CI 输出")

    data = [("已完成（有自动化证据）", counts["已完成"], GOOD),
            ("待验证（后端完成、缺整栈演示）", counts["待验证"], WARN),
            ("进行中", counts["进行中"], G1),
            ("未开始", counts["未开始"], "#c9c8c2"),
            ("未启动（附加项 P2，已挂起）", counts["未启动"], "#a9a8a2"),
            ("其他（状态列未使用上述关键词）", counts["其他"], SERIOUS)]
    total = sum(d[1] for d in data)

    x, y, h = 3.0, 54.0, 14.0
    span = 94.0
    for label, v, col in data:
        w = span * v / total
        ax.add_patch(FancyBboxPatch((x, y), max(w - 0.6, 0.8), h,
                                    boxstyle="round,pad=0,rounding_size=0.8",
                                    fc=col, ec="none", zorder=3))
        ax.text(x + max(w - 0.6, 0.8) / 2, y + h / 2, f"{v}", ha="center",
                va="center", fontsize=15 if v > 5 else 11,
                color=INK if col == WARN else "white", fontweight="bold", zorder=4)
        x += w

    ax.text(3.0, 46.0, f"共 {total} 条", fontsize=9.2, color=MUTED)
    ax.add_line(Line2D([3, 97], [43.0, 43.0], color=RULE, lw=1.0))

    # 行距 5.2（原 5.6）：给底部 3 行图注留出空隙，否则最后一条图例会与图注贴在一起
    ly = 39.0
    for i, (label, v, col) in enumerate(data):
        yy = ly - i * 5.2
        ax.add_patch(Rectangle((3.0, yy), 2.6, 2.6, fc=col, ec="none"))
        ax.text(7.0, yy + 1.3, label, va="center", fontsize=9.4, color=INK)
        ax.text(76.0, yy + 1.3, f"{v} 条", va="center", ha="right", fontsize=9.4,
                color=INK2)
        ax.text(84.0, yy + 1.3, f"{v * 100 / total:.0f}%", va="center", ha="right",
                fontsize=9.4, color=INK2)

    caption(ax, "归类规则与图中数字同源：req_status_buckets() 读 docs/00 的状态列，按首个命中关键词独占归类\n"
                "（已完成 / 待验证 / 进行中 / 未开始 / 未启动）；一个都没命中的记为「其他」，是状态写法不统一的后果。\n"
                "make check-traceability 按关键词出现次数统计，同一格两个词会重复计入，因此它的加总不等于条数。",
            y=1.0)
    save(fig, "08-需求状态分布.png")


if __name__ == "__main__":
    print("generating diagrams ->", OUT)
    fig_architecture()
    fig_calls()
    fig_dataflow()
    fig_flow_m1()
    fig_flow_m2()
    fig_flow_m3()
    fig_progress()
    fig_req_status()
    print("done.")
