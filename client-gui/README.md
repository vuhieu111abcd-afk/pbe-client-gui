# PBE Client Manager

Ứng dụng Java 17 quản lý nhiều tài khoản dựa trên giao thức của `PBE72_X1.jar`. Chạy CLI theo mặc định để dùng trên VPS; thêm `--gui` để mở Swing trên máy có desktop. GUI bản 1.2 đã đăng nhập live, tải dữ liệu và vào nhân vật. GUI mặc định không ghi log opcode; thêm `debug` để mở tab Opcode. Những tác vụ dài vẫn cần nghiệm thu live theo từng cấu hình.

[Menu Auto50](docs/AUTO50.md) từ `AUTO50_X1.jar` đã được ghép vào cùng lõi PBE trên `main`; không cần đổi client hoặc đăng nhập lại để chuyển tác vụ. Auto50 mới được kiểm thử offline.

## Headless CLI trên VPS

JAR mặc định mở CLI trong terminal và không dựng Swing GUI. Launcher dùng `-Djava.awt.headless=true`, `SerialGC`, `-Xss512k`, heap ban đầu 16 MB và trần heap mặc định 256 MB; đặt `PBE_XMX` để đổi trần heap. Muốn so sánh RAM thực tế, đo cùng số tài khoản và cùng auto trên VPS bằng `\memory`; trần heap không phải trần RSS.

Mỗi account có thể lưu proxy SOCKS5 riêng khi thêm: `\add Acc1 username1 --proxy host:port:user:pass`. Dạng `host:port:pass` dùng user `proxyuser`. Dùng `\proxy` để xem hoặc `\proxy <địa chỉ>` để sửa account đang chọn; GUI có ô proxy trong Thêm tài khoản/Cài đặt hồ sơ. Proxy lưu cùng account và dùng lại sau khi mở app; mật khẩu game không lưu xuống đĩa. Xem [hướng dẫn proxy](../README.md#proxy-socks5-riêng-từng-tài-khoản).

Sau khi build, chạy từ thư mục `client-gui`:

~~~sh
./run-headless.sh
# JAR trực tiếp cũng chạy CLI mặc định
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar
~~~

Để thêm tài khoản và đăng nhập, hãy mở CLI trong terminal tương tác:

~~~text
\add Acc1 username1
\login 0
~~~

Bỏ mật khẩu khỏi lệnh `\add`; CLI hỏi mật khẩu lúc đăng nhập. Nếu đang ở SSH/tmux có terminal tương tác, Java `Console.readPassword` che ký tự nhập. Hồ sơ tài khoản lưu ở `~/.pbe-client`; mật khẩu không lưu vào file. Khởi động lại CLI chỉ tự chọn hồ sơ đầu tiên, không tự đăng nhập.

Cú pháp đầy đủ: `\add <tên> <username> [password] [host] [port] [nhân_vật] [--proxy host:port:user:pass]`. Ví dụ lưu nhân vật ưu tiên: `\add Acc4 username4 - nj4.teamobi.com 14444 lv20full4`. Dấu `-` bỏ qua mật khẩu để CLI hỏi khi login; tên nhân vật phải khớp tên trên server. Hồ sơ mới mặc định bật reconnect, tối đa 4 lần thử (chờ 7, 9, 13, 21 giây); hồ sơ cũ giữ cài đặt đã lưu. Khi vào ONLINE thành công, bộ đếm thử lại được đặt về 0 cho lần mất kết nối tiếp theo. Nhân vật ưu tiên được tự chọn sau đăng nhập, kể cả reconnect.

Nếu mất kết nối khi Tàn sát chuyển sang PK âm, client giữ tác vụ Tàn sát bên dưới, map/khu bãi up và trạng thái PK âm chưa hoàn tất. Sau khi vào lại đúng nhân vật, client quay về map/khu đã lưu rồi khôi phục tác vụ; PK âm tiếp tục kể cả khi kinh nghiệm đã xuống dưới ngưỡng kích hoạt. Bộ đếm 4 lượt chết của PK âm bắt đầu lại sau reconnect. Các lần đăng nhập lại thất bại và lần disconnect tiếp theo không xóa thông tin khôi phục. Lệnh dừng auto hoặc logout vẫn hủy khôi phục.

Chuyển map không in thông báo hoặc lặp lại dòng ONLINE. `\status` hiển thị phần trăm kinh nghiệm đã đạt trong cấp hiện tại theo bảng server; nếu chưa có mốc cấp tiếp theo sẽ ghi rõ thay vì đoán phần trăm.

`\login all` đăng nhập từng tài khoản và hỏi mật khẩu cho tài khoản chưa có mật khẩu trong RAM. Chọn nhân vật theo số được in, thường là `0`. Đổi tài khoản điều khiển bằng `\select <tên/số>`; kết nối của tài khoản khác vẫn chạy. Thoát bằng `\exit` để ngắt các phiên gọn gàng.

Chọn `\select all` để áp dụng các lệnh tiếp theo cho **tất cả tài khoản đã lưu**. Dòng nhắc chuyển sang `[PBE: ALL (... tài khoản)]>` và giữ chế độ này sau mỗi lệnh:

~~~text
\select all
\login
\gm22
ts
\status
p
\logout
\select Acc1
~~~

`\login` dùng mật khẩu riêng của từng tài khoản (hỏi nếu chưa có), giữ hàng chờ kết nối hiện tại và không đăng nhập lại phiên đang hoạt động. Lệnh game như `\gm22`, `ts`, `p` hoặc `\cmd <lệnh>` được gửi vào từng phiên online; tài khoản chưa vào nhân vật sẽ báo riêng, các tài khoản khác vẫn chạy. Lệnh chuyển map được gửi cho tất cả nhưng thời gian đến nơi tùy từng phiên; chờ đến map rồi mới bật `ts`. Menu/form, `\char`, `\zone` cũng áp dụng riêng trên trạng thái của từng phiên, vì vậy chỉ dùng cùng chỉ số menu khi các tài khoản đang mở đúng cùng mục. `\select <tên/số>` (hoặc thêm tài khoản mới) thoát chế độ ALL. Đổi proxy và xóa hồ sơ vẫn cần chọn tài khoản cụ thể; `\status <tên/số>`, `\login <tên/số>` và `\logout <tên/số>` ưu tiên tài khoản ghi trong lệnh.

Mở `\help` trong CLI để xem tất cả lệnh. Các lệnh chính:

| Lệnh | Công dụng |
|---|---|
| `\acc`, `\select <tên/số/all>`, `\add <tên> <user>` | Tài khoản |
| `\login [tên/số/all]`, `\logout [tên/số/all]` | Kết nối |
| `\char <số/tên>`, `\status [tên/số]` | Nhân vật và trạng thái |
| `\memory [gc]`, `\memscan [tên/số]` | Đo bộ nhớ tiến trình online; quét static collection theo account |
| `\menu`, `\nst`, `\tasks`, `\auto50` | Menu client/NST/Auto 10–20/Auto50 |
| `cd50`, `as50`, `auto50 on`, `auto50 off`, `\messages` | Cài đặt Auto50, bật/tắt, xem thông báo client |
| `\choose <số>`, `\form`, `\set c0 on`, `\set t0 50`, `\save`, `\cancel` | Chọn và sửa form |
| `\chat map <nội dung>`, `\chat pm <tên> <nội dung>` | Chat |
| `ts`, `hd`, `cd`, `ky`, `p` hoặc `\cmd <lệnh>` | Lệnh client gốc |
| `\exit` | Đóng CLI và kết nối |

Để giữ CLI và terminal khi rời SSH/Remote Desktop, chạy trong `tmux`; detach bằng `Ctrl+B`, rồi `D`; kết nối lại bằng `tmux attach -t pbe`. Không chạy CLI qua `nohup` hoặc chuyển stdin từ `/dev/null`: CLI cần terminal để đọc lệnh và hỏi mật khẩu.

## Swing GUI và debug

Mở Swing GUI trên desktop Linux/macOS/Windows bằng `--gui`. Trên Linux cần phiên desktop với `DISPLAY` hợp lệ:

~~~sh
./run.command --gui
java -Dfile.encoding=UTF-8 -jar dist/PBE-Client.jar --gui
~~~

Mở CLI debug bằng `./run-headless.sh debug`; GUI debug bằng `./run.command --gui debug`. Trên Windows dùng `run.bat --gui`. Tab Opcode chỉ xuất hiện trong GUI debug.

Bản JAR cần Java 17 trở lên. Trên Windows có `run.bat`; launcher Windows chưa được thử trên Windows. Ứng dụng macOS đóng gói trên Mac không dùng trên Linux. Cũng chấp nhận `--debug` thay cho `debug`. Log Opcode chỉ bắt đầu khi mở GUI với debug; CLI debug không có tab Opcode.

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

- Menu chính: 16 mục gốc, **Menu Auto50** và **Đập đồ riêng · Lọc và nâng trang bị**; NST: 13 mục; Auto 10/20: 8 mục.
- `dapdo` / `\dapdo` mở [đập đồ riêng](docs/GEAR.md). Bật cờ trong form rồi bật auto; nâng mọi trang bị hợp lệ đang mặc, không yêu cầu đang chạy Auto50. Wanted chỉ dùng để nhặt/mặc bổ sung sau lọc. `c1` cho phép nâng bình thường từ +9 lên +10 trở lên, mặc định bật. `c2` bật mồi thử nghiệm (mặc định tắt): giữ đồ rác, đá cấp 1–4 (ID 0–3), tách sau thành công và lọc seed. Bản có mồi mới chỉ build, chưa chạy test/live test. Yên giữ lại tối thiểu 10.000, lưu riêng từng tài khoản.
- Các form PK âm, PK người, list PK/không PK, kích yên, skill, nhóm, buff, ON/OFF, hang động, chặn spam, ưu tiên dùng callback của JAR gốc.
- Auto PK âm hồi sinh trước khi xét kết thúc. Sau khi tăng hiếu chiến, bot chờ tối đa 4 lần bị giết ở khu giảm kinh nghiệm; chưa đạt mốc âm thì quay lại đánh tăng hiếu chiến rồi lặp chu kỳ. Đạt mốc âm hơn 15% theo cách tính của client gốc thì trở lại tác vụ auto cùng map/khu đã lưu, kể cả chưa đủ 4 lượt. Bộ đếm riêng từng tài khoản, chỉ tính mỗi lần chết một lần và được xóa khi bắt đầu đợt PK mới.
- “Tự động” chuyển thành form gồm 28 tùy chọn và 7 thông số; reconnect đặt trong **Cài đặt hồ sơ** để dùng cơ chế thử lại có giới hạn của GUI.
- Item Nhặt / Item Del chuyển thành danh sách ID, lưu bằng định dạng cài đặt gốc. Đây là ID template, không phải số ô túi.
- Bộ phân tích lệnh gốc A.f được giữ nguyên. **Tra lệnh** liệt kê 97 tiền tố tìm được trong bộ phân tích; việc nhận lệnh không đồng nghĩa mọi tác vụ đã được thử live.
- Cài đặt mod nằm tại .pbe-client/client-settings/<UUID>/, độc lập với hồ sơ đăng nhập. Các tác vụ PBE không tự phát lại sau reconnect. Auto50 được tiếp tục nếu đang chạy khi phiên tự reconnect; dừng bằng `p`, `auto50 off` hoặc logout thì không tự chạy lại. Xem [cơ chế đăng nhập lại của Auto50](docs/AUTO50.md#đăng-nhập-lại-và-nhiều-tài-khoản).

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
- Đã live 2 account thật đồng thời trong 30 phút với `ts` → `nvhn` → Auto50; peak RSS 96,6 MiB trên macOS. Xem [bảng đo và giới hạn suy diễn](../README.md#kết-quả-live-2-account--30-phút-auto--08122026) cùng [RSS thô](docs/live-rss-2026-12-08.csv). Chưa có dữ liệu 5–10 hoặc 100 account trên VPS.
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
- GameState: nhân vật, túi đồ và trạng thái thuộc riêng từng phiên; template bất biến được chia sẻ theo host/port/server/bộ version, cache có giới hạn.
- ProfileStore: cấu hình độc lập, thay file qua file tạm; bỏ qua file hỏng và báo lỗi. Password game chỉ giữ trong RAM, không ghi file; key password trong hồ sơ cũ được xóa khi nạp.
- Gui: Swing EDT, snapshot cập nhật khoảng 500 ms, không đọc socket trên luồng UI.

Xem [kết quả xác minh](docs/VERIFICATION.md) và [hướng dẫn clone/chạy trên VPS](../README.md).
