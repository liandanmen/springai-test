# 把 Demo 挂到公网：方案与操作手册

> 目的：让面试官点开一个链接就能用，而不是让他 clone 代码。
> 本文只讨论"怎么把已经能跑的 docker compose 暴露出去"，不涉及代码改动。

---

## 先看结论

| 方案 | 成本 | 需要域名 | 需要备案 | 稳定性 | 建议时机 |
|---|---|---|---|---|---|
| A. cloudflared 快速隧道 | 免费 | 不需要 | 不需要 | 电脑关机就断 | **现在就用** |
| B. 香港/海外 VPS | ¥30~60/月 + 域名 ¥50/年 | 需要 | **不需要** | 7×24 | 投简历前 1~2 个月 |
| C. 国内云服务器 | 学生机 ¥60~100/月 | 可选 | 用域名则**需要** | 7×24 | 只在国内访问且愿意等备案 |

**备案的真相**：备案绑定的是「域名 + 大陆服务器」，跟"有没有服务器"无关。
- 用 `http://1.2.3.4:8080` 这种纯 IP 访问：不涉及备案，但没 HTTPS、体验差
- 用 `https://kb.example.com` + 大陆服务器：必须 ICP 备案，周期约 2~3 周，且域名要实名
- 用 `https://kb.example.com` + 香港/海外服务器：**不需要备案**，代价是延迟略高（约 30~80ms）

对一个作品展示站来说，**方案 B 是最优解**：免备案、有 HTTPS、成本可控。

---

## 方案 A：cloudflared 快速隧道（免费，5 分钟）

原理：在你的机器和 Cloudflare 边缘之间建一条出站长连接，Cloudflare 把公网请求转发进来。
**不需要公网 IP、不需要开路由器端口、自动带 HTTPS。**

### A1. 安装

虚拟机（Linux）：

```bash
curl -L https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64 \
  -o /usr/local/bin/cloudflared
chmod +x /usr/local/bin/cloudflared
cloudflared --version
```

Windows（如果想让隧道从宿主机走）：

```powershell
winget install --id Cloudflare.cloudflared
```

### A2. 启动隧道

指向本机 8080（也就是 Nginx）：

```bash
cloudflared tunnel --url http://localhost:8080
```

输出里会有这样一行：

```
https://random-words-here.trycloudflare.com
```

这个地址就是公网入口，手机 4G 也能打开。

### A3. 必须改 CORS（否则登录 403）

隧道域名每次重启都会变，而 CORS 白名单是精确匹配的。
本项目的 `WebConfiguration` 用的是 `allowedOriginPatterns`，**支持通配符**，所以加一条模式即可：

```bash
cd /opt/app/springai-test
# 保留原地址，追加一条通配（逗号分隔，不要有空格）
sed -i 's#^CORS_ALLOWED_ORIGINS=.*#CORS_ALLOWED_ORIGINS=http://192.168.88.50:8080,https://*.trycloudflare.com#' .env
docker compose -f docker-compose.prod.yml up -d app
```

验证（返回 200 而不是 403）：

```bash
curl -s -o /dev/null -w '%{http_code}\n' -X POST https://你的隧道域名/login \
  -H 'Origin: https://你的隧道域名' -H 'Content-Type: application/json' \
  -d '{"username":"x","password":"y"}'
```

### A4. 后台运行（关掉终端不断）

```bash
nohup cloudflared tunnel --url http://localhost:8080 > /tmp/tunnel.log 2>&1 &
grep -o 'https://[a-z0-9-]*\.trycloudflare\.com' /tmp/tunnel.log | head -1
```

### A5. 已知限制

| 限制 | 影响 |
|---|---|
| 地址每次重启都变 | 发简历时链接会失效，所以它只适合"临时演示" |
| 你的电脑关机 / 断网就断 | 面试前要提前开好 |
| 免费版无 SLA | 演示前务必自己先点一遍 |
| SSE 流式输出 | Cloudflare 支持，但要确认 Nginx 侧 `proxy_buffering off` 已开（本仓库已配） |

---

## 方案 B：香港/海外 VPS + 域名 + 自动 HTTPS（推荐长期）

### B1. 选型

| 项 | 建议 | 说明 |
|---|---|---|
| 配置 | 2 核 2G 起，最好 2 核 4G | 实测 5 个容器约 1.7GB；2G 机器首次构建会 OOM，必须加 swap |
| 系统 | Ubuntu 22.04 / 24.04 | 命令和本文一致 |
| 地区 | 香港、新加坡、日本 | 免备案；国内访问延迟可接受 |
| 带宽 | 1~3 Mbps 足够 | 这是文本型应用，只有静态资源走带宽 |
| 成本 | 约 ¥30~60/月 | 年付通常更便宜；学生有优惠可以找 |

### B2. 迁移步骤

```bash
# 1. 装 Docker
curl -fsSL https://get.docker.com | sh

# 2. 加 swap（2G 内存的机器必做，否则 Maven 构建会被 OOM 杀掉）
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# 3. 拉代码（前后端放在同一级目录）
mkdir -p /opt/app && cd /opt/app
git clone <后端仓库> springai-test
git clone <前端仓库> aifirst-test

# 4. 配置
cd springai-test
cp .env.prod.example .env
vim .env    # 3 个数据库密码、2 个 API Key、JWT 密钥、CORS 地址、限流额度

# 5. 启动
docker compose -f docker-compose.prod.yml up -d --build

# 6. 灌演示数据
bash deploy/reset-demo.sh
```

### B3. 加 HTTPS（Caddy 最省事）

Caddy 会自动申请并续期 Let's Encrypt 证书，配置只有几行。
**思路**：把容器的 8080 只监听本机，让 Caddy 占 80/443 并转发进来。

```bash
# 1. 让 kb-web 只监听本机回环（改编排文件里的端口映射）
#    "8080:80"  →  "127.0.0.1:8080:80"

# 2. 装 Caddy
sudo apt install -y debian-keyring debian-archive-keyring apt-transport-https curl
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list
sudo apt update && sudo apt install -y caddy

# 3. 配置 /etc/caddy/Caddyfile
```

```caddyfile
kb.example.com {
    encode gzip
    reverse_proxy 127.0.0.1:8080 {
        # SSE 流式输出不要缓冲
        flush_interval -1
    }
}
```

```bash
sudo systemctl reload caddy
```

前提：域名的 A 记录已指向服务器公网 IP，且安全组放行 80 / 443（证书签发要用 80）。

### B4. 迁移后必须同步的配置

| 配置项 | 改成 |
|---|---|
| `CORS_ALLOWED_ORIGINS` | `https://kb.example.com` |
| 安全组 | 只放 22 / 80 / 443；**不要**开放 8080 和数据库端口 |
| `RATE_LIMIT_GLOBAL_DAILY_LLM_CALLS` | 按预算压到 100~300 |

---

## 方案 C：国内云服务器（需要备案）

只有在"必须国内低延迟"或"公司要求"时才选。

流程：

1. 买服务器（学生机便宜）+ 买域名（需实名）
2. 提交 ICP 备案（在云厂商控制台操作，需提供身份证、拍照核验）
3. 等待管局审核，通常 **7~20 个工作日**
4. 备案通过后才能用域名对外提供服务

注意：**备案期间域名不能对外访问**，所以这件事要提前一个月安排，不能临到投简历才做。

---

## 公网暴露前的安全清单

| 项 | 现状 | 必须做 |
|---|---|---|
| HTTPS | 内网 HTTP | 用方案 A/B，自带 TLS；纯 HTTP 会让 JWT 明文传输 |
| 接口文档 | 生产已关闭（`SPRINGDOC_*=false`） | ✅ 已完成 |
| CORS | 白名单精确匹配 | 公网时改成真实域名，**不要用 `*`**（会与 `allowCredentials` 冲突） |
| AI 成本 | 每用户限流 + 全局日配额 300 | 公网前把日配额压到预算内 |
| 注册接口 | **无限流** | ⚠️ 待补：建议按 IP 限流（如 3 个/小时） |
| 磁盘 | 上传 5 次/10 分 + 单文件 2MB | 加 cron 每天跑 `deploy/reset-demo.sh` |
| 数据库端口 | 未映射到宿主机 | ✅ 已完成，公网机器上也不要开 |
| 日志 | `docker logs` | 长期跑建议加日志轮转（`/etc/docker/daemon.json` 里配 `log-opts`） |

补注册限流的思路（还没实现，可以先记着）：
在 `RateLimitInterceptor` 的 `rules` 里加一条，key 用 **IP 而不是 userId**（注册时还没有 userId），
即 `request.getRemoteAddr()`，把 `X-Forwarded-For` 也纳入考虑（经过 Nginx 后 `remoteAddr` 是容器 IP）。

---

## 演示时的建议

1. **提前 10 分钟开好**隧道 / 确认服务器在线，自己用手机 4G 点一遍
2. 准备一个**只读演示账号**（不要给面试官 `demo` 的写权限，避免他误删数据）
3. README 里放一段 **15 秒 GIF**：上传 → 提问 → 点引用跳原文。链接可能失效，录屏不会
4. 面试时优先演示**引用溯源**——这是与其他"套壳 ChatGPT"项目最大的区别

---

## 成本估算（按月）

| 项 | 方案 A | 方案 B |
|---|---|---|
| 服务器 | 0 | ¥30~60 |
| 域名 | 0 | ¥4（¥50/年） |
| HTTPS 证书 | 0（自带） | 0（Let's Encrypt） |
| 大模型调用 | 按量，日配额 300 封顶 | 同左 |
| **合计** | **≈ 0** | **¥35~65 + 模型费用** |

模型费用取决于百炼与 DeepSeek 的实时价目，建议先用日配额 100 观察一周，再决定放多少。