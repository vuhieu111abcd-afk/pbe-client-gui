# PBE Client Manager

Menu [Đập đồ riêng · Lọc và nâng trang bị](client-gui/docs/GEAR.md) nâng mọi trang bị hợp lệ đang mặc, chạy kèm auto PBE và giữ tối thiểu 10.000 yên cho đập/luyện đá. Mở bằng `dapdo` hoặc `\dapdo` sau khi vào nhân vật. Luyện 3 viên cùng cấp, trần đá theo mức nâng tiếp theo, dừng ở giới hạn thật của trang bị. `c1` mặc định bật để nâng bình thường theo tỷ lệ game cả từ +9 lên +10 trở lên. `c2` bật mồi thử nghiệm: đá cấp 1–4 (ID 0–3), tách sau thành công, lọc seed từ 15 kết quả. Bản có mồi mới chỉ build, chưa chạy test hoặc live test.

Quản lý nhiều tài khoản PBE trong một tiến trình, mỗi tài khoản có kết nối, trạng thái và cài đặt riêng. Mặc định chạy giao diện dòng lệnh để tiết kiệm RAM trên VPS; có thể bật Swing GUI với `--gui`. Không dựng đồ họa game. Mặc định không ghi log opcode; thêm `debug` khi mở để chẩn đoán.

Repository gồm mã GUI trong `client-gui/` và hai JAR đầu vào `PBE72_X1.jar`, `AUTO50_X1.jar` cần thiết để build. Không cần source server, Maven hoặc CFR. Bản build, mật khẩu và cấu hình tài khoản cá nhân không nằm trong Git.

**Menu Auto50** được ghép vào cùng phiên PBE trên `main`. Dùng chung nhân vật, túi đồ và kết nối; cài đặt Auto50 tách riêng theo tài khoản. Xem [cách dùng Auto50](client-gui/docs/AUTO50.md). Phần Auto50 đã kiểm thử offline, cần nghiệm thu chuỗi nhiệm vụ trên server thật.

## Cài đặt trên VPS Ubuntu/Debian

Headless CLI chạy trong phiên SSH/terminal, không cần desktop hay X11. Build cần Git, Python 3 và JDK 17 trở lên. Nếu muốn bật Swing GUI, VPS cần có desktop và `DISPLAY` hợp lệ.

Ubuntu 22.04/24.04 hoặc Debian 12:

```sh
sudo apt update
sudo apt install -y git python3 openjdk-17-jdk fonts-dejavu-core
```

Debian 13 có thể cài `default-jdk` thay `openjdk-17-jdk` (mặc định Java 21). Kiểm tra `java -version` và `javac -version` đều từ 17 trở lên. Tham khảo gói chính thức [Ubuntu](https://packages.ubuntu.com/en/noble/openjdk-17-jdk) và [Debian 13](https://packages.debian.org/trixie/default-jdk). Chưa nghiệm thu app trên VPS/Linux hoặc Java 21.

Clone repo private bằng tài khoản GitHub có quyền truy cập:

```sh
git clone --branch main https://github.com/vuhieu111abcd-afk/pbe-client-gui.git
cd pbe-client-gui/client-gui
sh build.sh
./run-headless.sh
```

Repo private cần GitHub CLI đã đăng nhập hoặc SSH key. Dùng SSH: `git clone --branch main git@github.com:vuhieu111abcd-afk/pbe-client-gui.git`. Tránh đặt token trong URL, history lệnh, file được commit, hoặc đối số mật khẩu.

## Dùng CLI

```sh
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar
```

Sau build, chạy chỉ cần Java. `./run-headless.sh` bật Java không đồ họa, `SerialGC`, heap ban đầu 16 MB và trần heap mặc định 256 MB (`PBE_XMX=384m ./run-headless.sh` để đổi). JAR chạy trực tiếp cũng mặc định vào CLI nhưng không nhận các tham số launcher này nếu không tự truyền cho JVM.

Thêm tài khoản rồi đăng nhập. Bỏ qua mật khẩu ở lệnh `\add`: khi đăng nhập CLI sẽ hỏi mật khẩu trong terminal; terminal hỗ trợ `Console.readPassword` sẽ không hiện ký tự khi nhập.

```text
\add Acc1 username1
\login 0
```

CLI chọn tài khoản đầu tiên khi khởi động, nhưng không tự đăng nhập. Chọn nhân vật bằng số trong danh sách, ví dụ `0`. Với nhiều tài khoản, `\acc` liệt kê, `\select 1` đổi tài khoản, `\login 1` đăng nhập tài khoản 1, hoặc `\login all` lần lượt đăng nhập tài khoản chưa kết nối. `\status 1` xem trạng thái tài khoản 1. CLI không lưu mật khẩu vào hồ sơ; nhập mật khẩu khi được hỏi.

Nhập `\help` để xem danh sách đầy đủ. Lệnh hay dùng:

| Lệnh | Công dụng |
|---|---|
| `\acc`, `\select <tên/số>`, `\add <tên> <user>` | Liệt kê, chọn và thêm tài khoản |
| `\add ... clone <tên_nguồn>`, `\clone <nguồn> <đích>` | Sao chép toàn bộ cài đặt (menu, lọc/nhặt đồ, PK âm, Auto50, đập đồ, On/Off, reconnect) sang tài khoản mới hoặc có sẵn |
| `\add <tên> <user> --proxy <host:port:user:pass>`, `\proxy` | Thêm account với proxy riêng, hoặc xem proxy đã lưu của account đang chọn |
| `\login [tên/số/all]`, `\logout [tên/số/all]` | Kết nối hoặc ngắt kết nối |
| `\char <số/tên>`, `\status [tên/số]` | Chọn nhân vật và xem trạng thái |
| `\memory [gc]`, `\memscan [tên/số]` | Đo RSS/heap/metaspace online; quét static collection của engine |
| `\menu`, `\nst`, `\tasks`, `\auto50` | Mở menu chính, NST, Auto 10/20 hoặc Auto50 |
| `dapdo`, `\dapdo` | Mở cài đặt lọc đồ, nâng trang bị đang mặc theo giới hạn thật, chạy kèm auto |
| `cd50`, `as50`, `auto50 on`, `auto50 off`, `\messages` | Cài đặt, bật/tắt và xem thông báo Auto50 |
| `\choose <số>`, `\form`, `\set t0 <giá trị>`, `\save`, `\cancel` | Chọn menu, chỉnh và lưu form |
| `\chat map <nội dung>`, `\chat pm <tên> <nội dung>` | Chat map hoặc chat riêng |
| Lệnh gốc như `ts`, `hd`, `cd`, `ky`, `p` | Gửi lệnh client; `\cmd <lệnh>` cũng dùng được |
| `\exit` | Đóng CLI và ngắt các phiên |

Khi đang ở menu hoặc màn chọn nhân vật, gõ số trực tiếp để chọn. Đổi tài khoản đang điều khiển bằng `\select <tên/số>`.

## Proxy SOCKS5 riêng từng tài khoản

Nhập proxy ngay khi thêm account (lệnh bên trong CLI):

```text
\add Acc1 username1 --proxy 158.178.230.234:1080:proxyuser:MAT_KHAU_PROXY
```

Dạng ngắn `host:port:pass` dùng username mặc định **proxyuser** như cấu hình trong ảnh của bạn. Nếu username khác, dùng `host:port:user:pass`; password có dấu `:` cũng dùng dạng đầy đủ. Proxy không xác thực dùng `host:port`. Host proxy hỗ trợ IPv4 hoặc tên miền; đây là proxy SOCKS5, không phải HTTP.

Proxy được lưu cùng hồ sơ từng account, giữ qua đóng app, đăng nhập lại và reconnect; không phải nhập lại. Không đặt proxy thì kết nối trực tiếp. Proxy lỗi sẽ báo lỗi cho account đó, không tự chuyển sang kết nối trực tiếp. Tên miền server game được gửi cho proxy phân giải.

Với account đã có, chọn account rồi đổi/xem/xóa proxy:

```text
\select 0
\proxy 158.178.230.234:1080:MAT_KHAU_PROXY
\proxy
```

`\proxy` không có tham số chỉ hiện địa chỉ và trạng thái xác thực, không hiện mật khẩu. `\proxy off` xóa cấu hình proxy, chuyển sang trực tiếp từ lần kết nối tới. Thay đổi khi đang online không ngắt phiên đang chạy; đăng xuất rồi đăng nhập lại để áp dụng ngay. Trong GUI, ô **Proxy SOCKS5** có trong **Thêm tài khoản / Cài đặt hồ sơ**, che nội dung nhập; xóa trống ô này để bỏ proxy.

Thông tin xác thực proxy được lưu dạng văn bản trong `~/.pbe-client/accounts/`, cùng hồ sơ account; trên Linux/macOS file chỉ cấp quyền đọc/ghi cho chủ sở hữu. Xóa account cũng xóa proxy đã lưu. Mật khẩu **game** vẫn chỉ giữ trong bộ nhớ và được hỏi khi đăng nhập. Hồ sơ có proxy dùng định dạng phiên bản 2; client cũ sẽ bỏ qua hồ sơ này thay vì vô tình đăng nhập trực tiếp.

Đã kiểm thử proxy giả lập và nhiều phiên offline. Người dùng đã live test proxy Oracle: kết nối SOCKS5 có xác thực, đăng nhập server game, đồng bộ dữ liệu và tải danh sách nhân vật thành công. Chưa xác minh phiên chơi dài hoặc nhiều proxy online đồng thời. Phần bắt tay dùng SOCKS5 TCP CONNECT theo [RFC 1928](https://www.rfc-editor.org/rfc/rfc1928) và xác thực user/pass theo [RFC 1929](https://www.rfc-editor.org/rfc/rfc1929).

## Sao chép cài đặt tài khoản (Clone Settings)

Bạn có thể clone toàn bộ cài đặt bên trong của một tài khoản (menu, lọc/nhặt đồ, PK âm, Auto50, đập đồ riêng, lịch Auto On/Off và tự reconnect) sang tài khoản mới hoặc tài khoản có sẵn:

```text
\add <tên> <username> [password] [host] [port] [nhân_vật] clone <tên_hồ_sơ_gốc> [--proxy host:port:user:pass]
```

Ví dụ cụ thể:
```text
# Thêm acc5 và clone toàn bộ cài đặt từ acc1:
\add acc5 username password nj3.teamobi.com 14444 TenNhanVat clone acc1

# Thêm acc5 clone từ acc1 kèm proxy SOCKS5 riêng:
\add acc5 username password nj3.teamobi.com 14444 TenNhanVat clone acc1 --proxy 158.178.230.234:1080:proxyuser:matkhau

# Dạng rút gọn (tự kế thừa host và port từ acc1):
\add acc5 username password clone acc1

# Sao chép cài đặt giữa 2 tài khoản đã có sẵn trong danh sách:
\clone acc1 acc2
```

- **Cài đặt được sao chép**: Menu client (`GuiExtras`), Lọc/nhặt đồ & item del & ưu tiên (`iuList`, `filterMode`, `filterModeSchema`, `loc_nhom`), PK âm (`Phongpkam`, `SettingPKam`), Auto50 (`vjvjAs50Cfg`, `vjAs50St`), đập đồ riêng (`GearSettings`, `GearBaitHistory`), On/Off (`autoOnOff`, `vjautoOnOff`), và cờ kết nối lại (`reconnect`, `retries`, `serverId`).
- **Độc lập và lưu bền vững**: Hai tài khoản có thư mục lưu riêng biệt (`~/.pbe-client/client-settings/<id>/`), các thay đổi sau này của một tài khoản hoàn toàn không ảnh hưởng đến tài khoản kia và được lưu vĩnh viễn qua các lần mở lại ứng dụng.
- **Proxy độc lập**: Proxy không bị sao chép từ tài khoản gốc mà được nhập riêng biệt bằng cờ `--proxy host:port:user:pass` (nếu không nhập `--proxy`, tài khoản sẽ kết nối trực tiếp). Trong Swing GUI, giao diện **Thêm tài khoản** có sẵn dropdown **Sao chép cài đặt từ**.

## Giữ CLI chạy sau khi rời VPS

Mở CLI trong `tmux` để giữ tiến trình và terminal khi SSH/Remote Desktop ngắt:

```sh
sudo apt install -y tmux
tmux new -s pbe
cd ~/pbe-client-gui/client-gui
./run-headless.sh
```

Tách phiên tmux bằng `Ctrl+B`, rồi `D`; kết nối lại bằng `tmux attach -t pbe`. Thoát êm bằng `\exit` trong CLI. Đăng xuất hoặc reboot VPS sẽ dừng chương trình; hiện chưa có tự khởi chạy lại hay tự đăng nhập sau reboot.

## Bật Swing GUI hoặc debug

Trong phiên desktop có `DISPLAY`, bật GUI:

```sh
./run.command --gui
# Hoặc:
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar --gui
```

Debug CLI: `./run-headless.sh debug`. Debug GUI: `./run.command --gui debug`. Debug bật thông tin chẩn đoán của client; hạn chế chia sẻ log có thông tin tài khoản.

## Cập nhật

Đóng app trước khi thay bản build. Trong thư mục repo:

```sh
git switch main
git pull --ff-only origin main
cd client-gui
sh build.sh
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar
```

## Dữ liệu và RAM

- Hồ sơ và cài đặt nằm ở `~/.pbe-client/`, tách khỏi thư mục clone. Muốn chuyển cấu hình từ Mac sang VPS, tự sao chép thư mục này qua kênh riêng; không commit vào repo. Cần nhập lại mật khẩu trên VPS.
- Nhiều tài khoản chạy chung một tiến trình. Mở 100 tiến trình Java riêng sẽ nhân bộ nhớ nền lên nhiều lần.
- Bản headless hiện tại chia sẻ template bất biến cùng server/version, sửa leak vòng đời Hang động, không giữ strong reference tới item đã rời world trong auto đập/nhặt đồ, dọn cooldown hết hạn, cho worker menu idle thoát sau 30 giây và giảm bản sao buffer gói tin.
- Dùng `\memory` để xem RSS hiện tại/đỉnh, heap, metaspace, class và thread của **tiến trình online**. `\memory gc` chạy full GC có chủ đích để phân biệt object còn được giữ với RSS chưa trả OS; lệnh này có thể làm auto dừng nhịp ngắn. `\memscan <tài khoản>` ước lượng static collection lớn của một engine.
- `session-log.txt` tự ghi một dòng `[MEMORY]` mỗi 60 giây. Đo với account và auto thật, so sánh lúc ổn định, sau 30–60 phút và sau reconnect/logout; không dùng bài 100 engine offline để suy ra RAM online.
- Chưa nghiệm thu 100 account online dưới 500 MB và chưa thể cam kết dưới 200 MB. Mỗi account vẫn cần classloader/static state riêng để cô lập game; nếu `\memory gc` cho thấy heap/metaspace vẫn tăng liên tục, gửi các dòng `[MEMORY]` kèm số account, loại auto và thời điểm đo.

### Kết quả live 2 account · 30 phút auto — 08/12/2026

Đo trên macOS, Java 17, hai account thật trong **cùng một tiến trình**, server `nj3.teamobi.com:14444`, `SerialGC`, `-Xms16m -Xmx256m -Xss512k`. Account A Lv45/Quạt và account B Lv24/Phi Tiêu tự chọn nhân vật, chạy `ts` 10 phút → `nvhn` 10 phút → Auto50 10 phút với cấu hình đúng phái. Auto50 bật nhặt/đập đồ, cộng điểm, thức ăn và tùy chọn reconnect. Cả hai đều nhận/trả NVHN và vào trạng thái `AUTO LEVEL 50`; `nvhn stop`, `auto50 off`, logout đều hoàn tất.

RSS được đọc từ `ps` 10 giây/lần, peak lấy từ `/usr/bin/time -l`; không dùng benchmark offline. Có **186 mẫu** cho toàn phiên, trong đó 181 mẫu thuộc 30 phút auto. [Dữ liệu RSS thô](client-gui/docs/live-rss-2026-12-08.csv).

| Giai đoạn | Số mẫu | RSS đầu → cuối (MiB) | Min–max (MiB) | Trung bình (MiB) |
|---|---:|---:|---:|---:|
| `ts` · 08:37:45–08:47:47 UTC | 61 | 81,2 → 92,4 | 81,2–92,4 | 90,2 |
| `nvhn` · 08:47:47–08:57:57 UTC | 60 | 95,6 → 93,3 | 93,2–96,5 | 94,0 |
| Auto50 · 08:57:57–09:07:57 UTC | 60 | 93,9 → 93,7 | 79,8–94,3 | 86,1 |
| Cả 30 phút auto | 181 | 81,2 → 93,7 | 79,8–96,5 | 90,1 |

- **Peak RSS của tiến trình: 101.351.424 byte = 96,6 MiB (~101,4 MB)** cho 2 account. Đây là số đo thực tế của một tiến trình, không phải RAM cộng dồn hai tiến trình.
- Sau logout + full GC: heap used **15,9 → 7,0 MiB**, metaspace used **14,0 → 10,2 MiB**, loaded classes **3.494 → 3.122**, cumulative unloaded classes **128 → 500**, threads **12**. Điều này xác nhận object/class được giải phóng; `/usr/bin/time` chỉ ghi peak, không được dùng để suy ra RSS cuối sau GC.
- Live test cũng phát hiện và đã sửa `auto50 on` bị mở nhầm menu, `as50` không được nhận diện, `\nvhn stop`/`\cave stop` giữ trạng thái resume, và password game bị ghi vào hồ sơ. Bản hiện tại không lưu password và tự xóa key password khỏi hồ sơ cũ khi nạp.
- Kết quả 30 phút không chứng minh hết leak dài hạn và **không được nhân tuyến tính lên 100 account**. Mục tiêu 100 account dưới 500 MB hoặc 200 MB vẫn cần một bài live test riêng trên VPS.

## Kiểm thử và tài liệu

```sh
cd client-gui
sh build.sh test
```

Bộ test tự động dùng server mô phỏng trên loopback. Nghiệm thu live 2 account 30 phút được ghi riêng ở mục Dữ liệu và RAM phía trên. Xem [hướng dẫn chức năng](client-gui/README.md) và [kết quả xác minh](client-gui/docs/VERIFICATION.md).
