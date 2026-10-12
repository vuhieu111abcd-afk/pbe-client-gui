# PBE Client GUI

GUI Java Swing để quản lý nhiều tài khoản PBE, mỗi tài khoản có kết nối, trạng thái và cài đặt riêng. Có menu/lệnh từ client gốc, chạy auto không dựng đồ họa game. Mặc định không ghi log opcode; thêm `debug` khi mở để chẩn đoán.

Repository gồm mã GUI trong `client-gui/` và `PBE72_X1.jar` cần thiết để build. Không cần source server, Maven hoặc CFR. Bản build, mật khẩu và cấu hình tài khoản cá nhân không nằm trong Git.

## Chạy trên VPS Ubuntu/Debian có desktop

Thực hiện trong Terminal của phiên desktop/Remote Desktop trên VPS. Cần Git, Python 3 và **JDK 17 trở lên có hỗ trợ desktop**; bản hiện tại đã kiểm thử bằng JDK 17 trên macOS. Không dùng gói Java chỉ có headless cho cửa sổ Swing.

Ubuntu 22.04/24.04 hoặc Debian 12:

```sh
sudo apt update
sudo apt install -y git python3 openjdk-17-jdk fonts-dejavu-core
```

Debian 13 có thể cài `default-jdk` thay `openjdk-17-jdk` (mặc định Java 21). Kiểm tra `java -version` và `javac -version` đều từ 17 trở lên. Tham khảo gói chính thức [Ubuntu](https://packages.ubuntu.com/en/noble/openjdk-17-jdk) và [Debian 13](https://packages.debian.org/trixie/default-jdk). Chưa nghiệm thu app trên VPS/Linux hoặc Java 21.

Clone repo private bằng tài khoản GitHub có quyền truy cập:

```sh
git clone https://github.com/vuhieu111abcd-afk/pbe-client-gui.git
cd pbe-client-gui/client-gui
sh build.sh
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar
```

GitHub yêu cầu xác thực Git bằng SSH key, GitHub CLI hoặc token khi clone private; mật khẩu đăng nhập website GitHub không dùng thay token cho Git HTTPS. Không đặt token vào URL clone hay ghi vào repo. Nếu SSH đã được thiết lập, dùng `git clone git@github.com:vuhieu111abcd-afk/pbe-client-gui.git`.

Mở chế độ debug:

```sh
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar debug
```

Sau build, chạy app chỉ cần Java; Python chỉ dùng trong bước build. File `.app` đóng gói trên Mac không dùng trên Linux. Nếu gặp `No X11 DISPLAY`/`HeadlessException`, hãy mở từ Terminal trong phiên desktop đang hoạt động; app hiện chưa có chế độ chạy nền hoàn toàn không giao diện.

Để thoát Terminal mà giữ app chạy trong phiên desktop, từ thư mục `client-gui`:

```sh
mkdir -p "$HOME/.pbe-client"
nohup java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar > "$HOME/.pbe-client/launcher.log" 2>&1 < /dev/null &
```

Đóng cửa sổ Remote Desktop chỉ giữ app chạy nếu máy chủ giữ nguyên phiên desktop. Đăng xuất desktop hoặc khởi động lại VPS có thể dừng app. Chưa có tự khởi động lại và tự đăng nhập toàn bộ tài khoản sau reboot.

## Cập nhật

Đóng app trước khi thay bản build. Trong thư mục repo:

```sh
git pull --ff-only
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
