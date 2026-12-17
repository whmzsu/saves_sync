# WebDAV 服务端兼容性实测

> 日期：2026-12-10
> 目的：M0 只验了 Apache `mod_dav`，但真实用户用的是**私有部署**（Nextcloud / Alist / NAS），必须确认同一套协议依赖在它们身上是否成立
> 范围：`If-None-Match`、`MOVE` 的 `Overwrite`、`LOCK` 的真实语义、中文名编码、PROPFIND 属性完整性
> 结论：**四家里只有 Nextcloud 与 Apache 完全合规；rclone 与 Alist 各有 1–2 处缺陷，但均不影响本项目的核心路径**——前提是把"防覆盖"从条件请求改成"文件名唯一"

---

## 1. 被测服务端

| # | 服务端 | 版本 | 部署方式 | 端口 | 代表场景 |
|---|---|---|---|---|---|
| 1 | **Apache `mod_dav`** | httpd 2.4 | Docker（M0 已测） | 8080 | 通用自建 / OMV 底座 |
| 2 | **Nextcloud** | 35.0.3（Apache + PHP 8.5） | Docker，SQLite | 8192 | **自建云盘第一选择** |
| 3 | **rclone serve webdav** | 1.76.1 | Docker，本地目录后端 | 8193 | 把现有存储/云盘转成 WebDAV |
| 4 | **Alist** | latest（xhofe） | Docker，本地存储驱动 | 8191 | **国内聚合/网盘挂载第一** |

> 群晖 DSM 无法容器化，未测。它的 WebDAV 实现基于 Apache `mod_dav`，按第 1 行推断应合规，但未实证。

统一凭据：`admin / <测试口令>`（口令不入库，见凭证清单）；统一探针脚本：`archive/dav-probe/dav_probe.sh`（15 项，已归档）。

---

## 2. 测试矩阵

`✅` 合规 · `⚠️` 可用但不规范 · `❌` 不符合（且会破坏假设）

| # | 能力 | Apache 2.4 | Nextcloud 35 | rclone 1.76 | Alist |
|---|---|---|---|---|---|
| 1 | `MKCOL` 建目录 | ✅ 201 | ✅ 201 | ✅ 201 | ✅ 201 |
| 2 | 逐级 `MKCOL`（a/b/c） | ✅ | ✅ | ✅ | ✅ 201 |
| 3 | `PUT` / `GET` 内容一致 | ✅ | ✅ | ✅ | ✅ |
| 4 | **`If-None-Match: *` → 412** | ✅ 412 | ✅ 412 | ❌ **201 覆盖** | ❌ **201 覆盖** |
| 5 | `PROPFIND Depth:1` | ✅ 207 | ✅ 207 | ✅ 207 | ✅ 207 |
| 6 | `getcontentlength` | ✅ | ✅ | ✅ | ✅ |
| 7 | `getlastmodified` | ✅ | ✅ | ✅ | ✅ |
| 8 | `href` 百分号编码 | ✅ | ✅ | ⚠️ 原始 UTF-8 | ✅ 编码 |
| 9 | `MOVE` 改名 | ✅ | ✅ 201 | ✅ 201 | ✅ 201 |
| 10 | `MOVE` 跨目录 | ✅ | ✅ | ✅ | ✅ |
| 11 | **`MOVE` + `Overwrite: F` → 412** | ✅ | ✅ 412 | ✅ 412 | ❌ **201 覆盖** |
| 12 | `LOCK` 发 Lock-Token | ✅ | ✅ | ✅ | ✅ |
| 13 | **`LOCK` 真拦（无 token 写 → 423）** | ✅ | ✅ 423 | ✅ 423 | ✅ 423 |
| 14 | 带 token 写入 | ✅ 204 | ✅ 204 | ⚠️ 201 | ⚠️ 201 |
| 15 | 中文名 PUT / 回读 | ✅ | ✅ | ✅ | ✅ |
| 16 | `HEAD` 有 ETag / Last-Modified | ✅ | ✅ | ✅ | ❌ **都没有** |
| 17 | 1 MB `PUT` 完整 | ✅ | ✅ | ✅ | ✅ |
| 18 | `DELETE` | ✅ | ✅ | ✅ | ✅ |

**小计**：Apache 18/18 · Nextcloud 18/18 · rclone 16/18（#4、#14）· Alist 14/18（#4、#11、#14、#16）

---

## 3. 三个真正的问题

### 3.1 `If-None-Match: *` 在 rclone / Alist 上失效

两家都**直接覆盖并返回 201**，不报 412。也就是说：把"目标已存在就拒绝"这个保护交给条件请求，在这两家上等于没有。

**影响评估：小。** 因为本项目的版本文件用 `versionKey` 命名（`v<ts>-<deviceIdShort>-<checksum8>`），**天然全局唯一，本来就不会重名**。`If-None-Match` 只是额外一道保险。

**但有一处必须改**：如果将来出现"覆盖同一版本号重传"的需求（例如上次传坏要修复），四家的行为是分裂的——rclone/Alist 静默覆盖，Apache/Nextcloud 直接 412 拒绝。

→ **修订：所有"覆盖"一律走 `DELETE` + `PUT`，不用条件请求。** 幂等，四家行为一致。

### 3.2 Alist 的 `MOVE` 不能用 `Overwrite: F` 防覆盖

这比 3.1 严重，因为它**返回 201（成功）并且真的覆盖了目标**，客户端无法察觉：

```
MOVE /a.txt -> /b.txt  (Overwrite: F)
  Alist      -> 201, b.txt 变成 a 的内容   ← 静默覆盖
  rclone     -> 412, b.txt 未变            ← 正确
  Nextcloud  -> 412, b.txt 未变            ← 正确
```

而且 Alist 在 `Overwrite: T`（默认覆盖）时反而返回 **500**，语义是反的。

**影响评估：小，但有一条硬约束。** 原子写流程是"`PUT` 临时名 `.tmp-<uuid>` → `MOVE` 到 `versionKey` 正式名"。目标名是唯一的新名字，**必然不存在**，`Overwrite` 根本不参与判断。

→ **约束：原子写的 `MOVE` 目标必须是"一定不存在的新名字"，绝不允许 MOVE 到一个可能已存在的名字。** 这条本来就是这个设计，现在变成不可违反的规则。

### 3.3 Alist 的 `HEAD` 没有 ETag / Last-Modified

`HEAD` 拿不到时间，但 **`PROPFIND` 里有 `getlastmodified` 和 `getetag`**（探测结果见 #7）。

→ **修订：判断新旧一律用 `PROPFIND` 的返回值，不用 `HEAD`。** 这也符合架构 §8.3"用 `PROPFIND Depth:1` 重建清单"的既有设计——本来就不该依赖 HEAD。

---

## 4. `LOCK` 是真的（四家都是）

这点值得单独说，因为"很多 WebDAV 实现只是假装支持 LOCK"是常见怀疑。实测四家**全部是真锁**：

| 服务端 | 无 token 写入 | 带 token 写入 |
|---|---|---|
| Apache | 423 Locked | 204 |
| Nextcloud | 423 Locked | 204 |
| rclone | 423 Locked | 201 |
| Alist | 423 Locked | 201 |

`201` vs `204` 只是"创建"与"无内容"的语义差异，都是 2xx，客户端按 2xx 处理即可。

> 一个实测细节：rclone 的锁**不会自动过期释放**，测试中同一文件二次 `LOCK` 会被自己上次的锁挡住（返回 423 且不给 token）。所以客户端**必须保证 `UNLOCK` 在 `finally` 里执行**，否则该文件会一直被锁住，直到服务端重启。这条要写进 `StorageBackend` 的实现约束。
>
> **v1.11 决策（2026-12-10）：首版不使用 `LOCK`。** 正因为"锁能不能释放"取决于客户端能否正常退出，而安卓上进程被杀是常态，锁的故障面（一次异常退出 → 该文件长期 423，只能等服务端重启）大于它带来的收益——防覆盖已由「版本文件名唯一」完全承担（架构 §8.6）。本节作为**能力事实**保留，实现中只探测 `LOCK`、不调用；上一句的 `finally` 约束降级为"将来若启用锁"的前提条件。

---

## 5. 可用性分级

| 等级 | 服务端 | 结论 |
|---|---|---|
| **A 完全合规** | Apache `mod_dav`、**Nextcloud** | 无需任何特殊处理 |
| **B 可用（有条件）** | rclone、Alist | 必须遵守三条硬约束：① 版本名唯一、覆盖走 DELETE+PUT ② 原子写 MOVE 目标必须是不存在的新名 ③ 新旧判断用 PROPFIND |
| **C 未测** | 群晖 DSM、坚果云、Seafile | 群晖按 Apache 推断应合规；坚果云需账号后补测 |

**结论：四家全部可用。** 本项目不依赖 `If-None-Match`、不依赖 `HEAD`、不 MOVE 到已存在名字——这三条约束同时满足时，B 级与 A 级行为等价。

---

## 6. 各服务端的 URL 填法（直接给用户看）

"配置云盘"是用户旅程的最低点，URL 填错是最常见的卡点。这里给出可直接复制的模板：

| 服务端 | WebDAV 地址 | 备注 |
|---|---|---|
| **Nextcloud** | `https://<域名>/remote.php/dav/files/<用户名>/` | 用户名是**登录名**，不是显示名；路径末尾的斜杠不能少 |
| **群晖 DSM** | `https://<NAS地址>:5006/` | 需在「套件中心」装 WebDAV Server，并勾选 HTTPS |
| **Alist** | `http://<地址>:5244/dav/` | 需先在 Alist 里添加至少一个存储，否则 `/dav` 是空的 |
| **坚果云** | `https://dav.jianguoyun.com/dav/` | 密码必须是「应用密码」，不是登录密码 |
| **rclone serve** | `http://<地址>:<端口>/` | 端口由 `--addr` 决定 |
| **Apache / OMV** | `http://<地址>:<端口>/<目录>/` | 取决于 `Alias` 配置 |

> 这一节应该直接进 UI 的「配置云盘」页面，做成可点选的预设 + 自动填充。用户填错一次就流失一次。

---

## 7. 对架构文档的修订（已落地）

| 修订 | 原表述 | 现表述 | 落点 |
|---|---|---|---|
| 防覆盖手段 | 依赖 `If-None-Match`（§8.6 隐含） | **版本名唯一为主保障**；`If-None-Match` 降为可选增强；覆盖一律 `DELETE` + `PUT` | §8.6 |
| 新旧判断 | 可用 `HEAD` | **一律 `PROPFIND`**，不用 `HEAD` | §8.6 |
| MOVE 目标 | MOVE 到 `versionKey` | **目标必须是必然不存在的新名**，禁止 MOVE 到可能存在的名 | §8.6 |
| 锁释放 | 未提 | **`UNLOCK` 必须在 `finally`**，否则文件被永久锁住（rclone 实证） | §8.6 |
| 服务端兼容 | "Apache 全项达标" | 四家实测矩阵，A/B 分级 | §8.9（新增） |

---

## 8. 复现方式

```bash
# 探针脚本（15 项，已从 dav-probe/ 归档到 archive/dav-probe/）
bash archive/dav-probe/dav_probe.sh "<baseurl>" <user> <pass> "<标签>"

# 起测试服务端（5300u）
docker run -d --name dav-nextcloud -p 8192:80 \
  -e SQLITE_DATABASE=nextcloud \
  -e NEXTCLOUD_ADMIN_USER=admin -e NEXTCLOUD_ADMIN_PASSWORD='<测试口令>' \
  -v /opt/save-sync-dav-test/nextcloud:/var/www/html nextcloud:latest

docker run -d --name dav-rclone -p 8193:8080 \
  -v /opt/save-sync-dav-test/rclone:/data \
  rclone/rclone:latest serve webdav /data/saves --addr :8080 --user admin --pass '<测试口令>'

docker run -d --name dav-alist -p 8191:5244 \
  -v /opt/save-sync-dav-test/alist:/opt/alist/data xhofe/alist:latest
```

测试环境仍在 5300u 上运行（`dav-nextcloud` 8192 / `dav-rclone` 8193 / `dav-alist` 8191 / `dav-test` 8080），M1 联调可直接复用。
