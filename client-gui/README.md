# PBE Client Manager

GUI desktop Java 17 cho nhiều tài khoản, dựa trên giao thức của PBE72_X1.jar và source server trong workspace. Bản 1.1 đã đăng nhập live, tải dữ liệu và vào nhân vật trên nj4.teamobi.com:14444. Bản 1.2 tắt log mặc định, giảm cấp phát dữ liệu giao diện và sửa giữ bộ nhớ của logic đã đóng; vẫn giữ menu riêng và lệnh chat của client gốc, không có bộ vẽ game. Những tác vụ dài vẫn cần nghiệm thu live theo từng cấu hình.

## Chế độ Headless CLI (Mặc định trên nhánh headless - Tối ưu VPS)

Chế độ Headless CLI chạy trực tiếp trên Terminal, không tạo cửa sổ đồ họa, tiết kiệm tối đa RAM và CPU. Rất thích hợp để treo trên VPS Linux hoặc máy cấu hình thấp.

Chạy trực tiếp:

~~~sh
./run-headless.sh
# Hoặc chạy JAR trực tiếp:
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar
~~~

Nếu muốn mở giao diện đồ họa Desktop (Swing GUI), thêm cờ `--gui`:

~~~sh
./run.command --gui
# Hoặc:
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar --gui
~~~

Bản JAR cần Java 17 trở lên. Trên Windows có run.bat; launcher Windows chưa được thử trên Windows. Ứng dụng macOS là bản build cục bộ, chưa notarize để phân phối công khai.

Mặc định không thu thập log opcode và không có tab Opcode. Khi cần chẩn đoán, đóng ứng dụng rồi thêm `debug` vào lệnh mở:

~~~sh
./run.command debug
# Hoặc chạy JAR:
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar debug
# Hoặc dùng runtime có sẵn trong ứng dụng Mac:
./release/PBEClient.app/Contents/MacOS/PBEClient debug
~~~

Windows: `run.bat debug`. Cũng chấp nhận `--debug`. Debug chỉ áp dụng cho lần mở đó; log bắt đầu từ lần khởi động, không khôi phục lịch sử trước đó. Trạng thái kết nối, lỗi và thông báo trong Menu client vẫn hiển thị ở chế độ thường.

## Sử dụng

1. Bấm **+ Tài khoản**, nhập tên hiển thị, username và mật khẩu. Host/port mặc định là server đã được chỉ định; có thể sửa cho từng hồ sơ.
2. Bấm **Đăng nhập**. Tiến trình hiện nhận khóa, xác thực và đồng bộ dữ liệu.
3. Chọn đúng nhân vật trong danh sách, bấm **Vào nhân vật**. Có thể đặt nhân vật ưu tiên trong cài đặt nếu muốn chọn tự động ở lần đăng nhập sau.
4. Thêm các tài khoản khác. Mỗi hồ sơ dùng tài khoản thật khác nhau; cùng username trên cùng host bị chặn đăng nhập trùng từ GUI.
5. Chọn một dòng để xem tài khoản đó. Checkbox dùng cho **Đăng nhập mục chọn** và **Ngắt mục chọn**.
6. Tab **Menu client** là màn hình chính sau khi vào nhân vật. Có **Menu chính**, **Menu NST**, **Auto 10 / 20**, nút **Tắt Auto (p)** và **Tra lệnh**. Các form lưu vào đúng hồ sơ đang chọn.
7. Chọn **Lệnh client** để chạy lệnh gốc như hd/cd/ky/ts/p; lệnh không được nhận diện sẽ báo lỗi. Chọn một kênh chat khi muốn gửi tin tới server; chat riêng cần tên người nhận.
8. Khi mở bằng `debug`, tab **Opcode · Debug** có bộ lọc, chi tiết hex giới hạn dung lượng và xuất log. Tạm dừng hiển thị không dừng nhận dữ liệu.
9. Khi cần gửi log để chẩn đoán, mở lại bằng `debug`, tái hiện lỗi và dùng **Xuất log đã che**. Payload đăng nhập và khóa phiên bị loại trước khi đưa vào log.

Cài đặt lưu tại thư mục .pbe-client trong home của người dùng, mỗi hồ sơ một file. Mật khẩu chỉ giữ trong bộ nhớ đến khi đóng ứng dụng, không được lưu vào file. Có thể đặt thư mục khác bằng tham số JVM -Dpbe.data=/duong/dan.

## Menu và lệnh

- Menu chính gốc: 16 mục; NST: 13 mục; Auto 10/20: 8 mục.
- Các form PK âm, PK người, list PK/không PK, kích yên, skill, nhóm, buff, ON/OFF, hang động, chặn spam, ưu tiên dùng callback của JAR gốc.
- “Tự động” chuyển thành form gồm 28 tùy chọn và 7 thông số; reconnect đặt trong **Cài đặt hồ sơ** để dùng cơ chế thử lại có giới hạn của GUI.
- Item Nhặt / Item Del chuyển thành danh sách ID, lưu bằng định dạng cài đặt gốc. Đây là ID template, không phải số ô túi.
- Bộ phân tích lệnh gốc A.f được giữ nguyên. **Tra lệnh** liệt kê 97 tiền tố tìm được trong bộ phân tích; việc nhận lệnh không đồng nghĩa mọi tác vụ đã được thử live.
- Cài đặt mod nằm tại .pbe-client/client-settings/<UUID>/, độc lập với hồ sơ đăng nhập. Lệnh/tác vụ đang chạy không tự phát lại sau reconnect.

## Đã có

| Chức năng | Tình trạng |
|---|---|
| Nhiều hồ sơ tài khoản, cấu hình riêng | Có; lưu UTF-8 theo UUID |
| Socket, XOR, hàng đợi, trạng thái riêng | Có; kiểm thử hai phiên đồng thời |
| Hàng đợi đăng nhập | Giãn 1,2 giây giữa lần bắt đầu, tối đa hai phiên đang khởi tạo |
| Reconnect theo tài khoản | Tùy chọn; mặc định tắt, có giới hạn số lần; không retry lỗi xác thực |
| Handshake và đăng nhập 2.5.1 | Đã kiểm chứng live |
| Đồng bộ data/map/skill/item | Đã kiểm chứng live; dữ liệu render không được dùng bởi GUI |
| Chọn nhân vật, HP/MP, tiền, túi đồ, danh sách kỹ năng | Đã nhận dữ liệu live |
| Danh sách NPC/quái/vật phẩm trong map | Đọc từ snapshot map; chưa theo dõi đầy đủ mọi biến động đối tượng |
| Dùng vật phẩm, chọn kỹ năng, mở và chọn menu NPC | Đã cài đặt theo source; dùng đồ được kiểm tra với server mô phỏng, chưa thử thao tác làm thay đổi trạng thái trên server thật |
| Bảng opcode, lọc, hex, xuất log đã che | Chỉ trong chế độ debug; tối đa 1.500 bản ghi mỗi phiên, 192 byte payload mỗi bản ghi |
| Đóng app/ngắt một tài khoản | Đóng socket và hủy retry; các phiên khác độc lập |

## Giới hạn hiện tại

- Chưa xác minh 100 tài khoản online trong 500 MB. Bài đo 100 engine chỉ khởi tạo offline đạt RSS đỉnh khoảng 311 MB, chưa có cửa sổ GUI, dữ liệu server hoặc auto; xem docs/VERIFICATION.md để biết phạm vi và cách đo lại. Không nhân mức RAM một tài khoản với số tài khoản, cũng không coi giới hạn heap là giới hạn tổng RAM.
- Không dựng đồ họa game và không có điều khiển di chuyển/đánh bằng chuột. Đây là lựa chọn thiết kế để giảm tải. Logic tọa độ, bản đồ, quái và chiến đấu gốc vẫn chạy khi cần cho auto/lệnh.
- Menu và form đã được kiểm thử ở môi trường không đồ họa. Chưa nghiệm thu toàn bộ auto, nhiệm vụ, PK, hang động, giao dịch hoặc lệnh phụ thuộc mục tiêu bằng tài khoản thật.
- Những lệnh mở màn hình game ngoài menu mod (rương, giao dịch, shop...) chưa có giao diện thay thế đầy đủ. Các bảng túi đồ/NPC cũ vẫn được giữ.
- Các mục chỉ đổi hình ảnh không tạo hình ảnh trong GUI. Reconnect của client gốc được chuyển sang phần cài đặt hồ sơ.
- Đổi trang bị hoặc các gói thay đổi túi thuộc luồng chưa hỗ trợ sẽ khóa thao tác túi để tránh gửi nhầm ô; cần ngắt/vào lại nhân vật để tải dữ liệu đầy đủ.
- Nếu request dùng đồ chưa có phản hồi, chương trình không tự gửi lại. Kiểm tra trạng thái; khi cần tái hiện để chẩn đoán, mở bằng debug.
- Tên opcode trong bảng debug không chứng minh payload đã được giải mã hoàn chỉnh. Gói chưa hỗ trợ được ghi nhận khi debug, không được suy diễn thành trạng thái.
- Source server và server live có thể khác nhau. Luồng đã thử thành công không chứng minh toàn bộ opcode tương thích.
- Live hiện mới dùng một tài khoản. Hai tài khoản thật đồng thời và tải 5–10 tài khoản vẫn cần người dùng thử; kiểm thử hai phiên đã chạy với server mô phỏng độc lập.
- Số tài khoản còn phụ thuộc hạn mức kết nối cùng IP trên server.
- Chưa có tự khôi phục mọi tác vụ hoặc lệnh gửi dở. Reconnect bắt đầu phiên mới và không phát lại thao tác dùng đồ.

## Build và kiểm thử

Không cần Maven hoặc tải dependency. Build dùng JDK 17, Python 3 và PBE72_X1.jar ở thư mục cha (đúng SHA256 được khóa trong tools/headless.py). Python chỉ cần khi build, không cần khi chạy app:

~~~sh
sh build.sh
sh build.sh test
~~~

Test dùng server mô phỏng chỉ bind loopback; môi trường sandbox chặn bind socket cần cho phép chạy kiểm thử ngoài sandbox. Bộ kiểm thử không kết nối server thật.

Tạo app macOS:

~~~sh
sh package-macos.sh
~~~

Nếu app đầu ra đã tồn tại, script yêu cầu di chuyển bản cũ trước để tránh ghi đè. Các file source server và JAR gốc không được sửa.

Công cụ chẩn đoán live nhận mật khẩu qua prompt/stdin, không qua tham số:

~~~sh
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar --live HOST PORT USERNAME
~~~

Mặc định dừng sau khi nhận danh sách nhân vật. Thêm --legacy để kiểm tra thêm mô hình dữ liệu của logic gốc; chế độ chẩn đoán này chặn toàn bộ gói tự gửi của logic gốc. Thêm --enter sẽ chọn nhân vật đầu tiên, nhận dữ liệu khoảng 5 giây rồi ngắt; chỉ dùng khi muốn kiểm tra nhân vật đầu tiên. GUI cho phép chọn nhân vật cụ thể.

## Kiến trúc

- Protocol: framing TCP, gói lớn S→C, modified UTF-8 và trạng thái XOR riêng.
- AccountSession: vòng đời kết nối, generation, xử lý packet, điều kiện thao tác.
- SessionManager: đăng nhập có giãn nhịp, giới hạn khởi tạo, ngăn trùng tài khoản.
- LegacyEngine: class loader riêng cho mỗi phiên; bytecode gốc được nối vào socket của AccountSession. Các callback menu/chát, form Java ME, RMS được chuyển thành điều khiển desktop và lưu theo UUID.
- Các luồng nhận gói và thao tác menu riêng biệt, tránh khóa nhau khi tác vụ gốc chờ phản hồi. Hàng đợi và nhật ký có giới hạn; ngắt tài khoản hủy cả luồng gốc lẫn socket.
- Image chỉ giữ chiều rộng/cao; Graphics/Canvas không vẽ, không giữ bitmap. Các resource JAR bất biến dùng chung; dữ liệu nhân vật và các biến static gốc cách ly theo session.
- Không cho bytecode gốc mở kết nối TCP/HTTP/SMS/file riêng. Kết nối, xác thực và reconnect do AccountSession quản lý. Không chỉnh sửa JAR gốc.
- GameState: dữ liệu và template chỉ thuộc một phiên; chưa chia sẻ cache giữa các tài khoản.
- ProfileStore: cấu hình độc lập, thay file qua file tạm; bỏ qua file hỏng và báo lỗi.
- Gui: Swing EDT, snapshot cập nhật khoảng 500 ms, không đọc socket trên luồng UI.

Xem [kết quả xác minh](docs/VERIFICATION.md) và [hướng dẫn clone/chạy trên VPS](../README.md).
