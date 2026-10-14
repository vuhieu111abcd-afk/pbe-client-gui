# PBE Client Manager

Menu [Đập đồ riêng · Lọc rồi nâng +4](client-gui/docs/GEAR.md) lọc option trước khi chọn Wanted, chạy kèm auto PBE và giữ tối thiểu 10.000 yên cho đập/luyện đá. Mở bằng `dapdo` hoặc `\dapdo` sau khi vào nhân vật. Tính năng đã có trên `main`, mới kiểm thử offline, chưa live test.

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

Sau build, chạy chỉ cần Java. `./run-headless.sh` bật Java không đồ họa, `SerialGC`, và heap ban đầu 16 MB. JAR chạy trực tiếp cũng mặc định vào CLI.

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
| `\login [tên/số/all]`, `\logout [tên/số/all]` | Kết nối hoặc ngắt kết nối |
| `\char <số/tên>`, `\status [tên/số]` | Chọn nhân vật và xem trạng thái |
| `\menu`, `\nst`, `\tasks`, `\auto50` | Mở menu chính, NST, Auto 10/20 hoặc Auto50 |
| `dapdo`, `\dapdo` | Mở cài đặt lọc đồ → chọn Wanted → nâng tối đa +4, chạy kèm auto |
| `cd50`, `as50`, `auto50 on`, `auto50 off`, `\messages` | Cài đặt, bật/tắt và xem thông báo Auto50 |
| `\choose <số>`, `\form`, `\set t0 <giá trị>`, `\save`, `\cancel` | Chọn menu, chỉnh và lưu form |
| `\chat map <nội dung>`, `\chat pm <tên> <nội dung>` | Chat map hoặc chat riêng |
| Lệnh gốc như `ts`, `hd`, `cd`, `ky`, `p` | Gửi lệnh client; `\cmd <lệnh>` cũng dùng được |
| `\exit` | Đóng CLI và ngắt các phiên |

Khi đang ở menu hoặc màn chọn nhân vật, gõ số trực tiếp để chọn. Đổi tài khoản đang điều khiển bằng `\select <tên/số>`.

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
- Nhiều tài khoản chạy chung một tiến trình GUI. Mở 100 cửa sổ Java riêng sẽ nhân bộ nhớ nền lên nhiều lần.
- Người dùng đo bản 1.2 khi auto: khoảng 145 MB cho 2 tài khoản, khoảng 155 MB khi thêm tài khoản thứ 3. Đây là số đo người dùng cung cấp, chưa phải benchmark VPS/100 tài khoản.
- Chưa cam kết 100 tài khoản trong 500 MB. Đo lại theo nhóm 5–10 tài khoản trên VPS với loại auto thực tế.

## Kiểm thử và tài liệu

```sh
cd client-gui
sh build.sh test
```

Kiểm thử dùng server mô phỏng trên loopback, không đăng nhập server thật. Xem [hướng dẫn chức năng](client-gui/README.md) và [kết quả xác minh](client-gui/docs/VERIFICATION.md).
