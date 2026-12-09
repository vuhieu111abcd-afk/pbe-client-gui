# Kết quả xác minh

## Live 2 account · `ts` → `nvhn` → Auto50 · 30 phút — 08/12/2026

- Chạy hai account thật trong cùng một tiến trình trên macOS/Java 17, server `nj3.teamobi.com:14444`, `SerialGC`, `-Xms16m -Xmx256m -Xss512k`. Tự chọn nhân vật đầu tiên: A Lv45/Quạt, B Lv24/Phi Tiêu.
- `ts` chạy 08:37:45–08:47:47 UTC; `nvhn` chạy 08:47:47–08:57:57; Auto50 chạy 08:57:57–09:07:57. Cả hai account nhận và trả được NVHN; Auto50 được cấu hình đúng phái, bật nhặt/đập đồ, cộng điểm, thức ăn và tùy chọn reconnect. Cuối giai đoạn cả hai đều có Auto50 hoạt động; `nvhn stop`, `auto50 off`, logout hoàn tất.
- Lấy **186 mẫu RSS** bằng `ps` mỗi 10 giây và peak bằng `/usr/bin/time -l`. Peak: **101.351.424 byte = 96,6 MiB**. Trung bình 181 mẫu trong 30 phút auto: **90,1 MiB**, min/max **79,8/96,5 MiB**. Chi tiết từng giai đoạn và bảng số liệu nằm trong [README gốc](../../README.md#kết-quả-live-2-account--30-phút-auto--08122026); [186 mẫu RSS/VSZ thô](live-rss-2026-12-08.csv).
- Sau logout + full GC: heap used 15,9 → 7,0 MiB; metaspace used 14,0 → 10,2 MiB; loaded classes 3.494 → 3.122; cumulative unloaded classes 128 → 500; threads 12. Không suy diễn RSS cuối từ peak của `time`.
- Phát hiện từ live test và đã sửa: `auto50 on` bị mở nhầm menu, `as50` không được nhận diện, `\nvhn stop`/`\cave stop` dùng nhầm stop dành cho reconnect nên tác vụ có thể tự tiếp tục. `HeadlessCli.handleInput` có regression test cho cả bốn đường lệnh này; preflight live xác nhận `auto50 on/off` và `nvhn stop` trước bài đo 30 phút.
- Kiểm tra file test phát hiện `ProfileStore` ghi password game dù tài liệu nói không lưu. Đã xóa key khỏi toàn bộ hồ sơ test, sửa store không ghi password và tự loại key khỏi hồ sơ cũ khi nạp mà không đọc secret cũ vào RAM. Test xác nhận password không được lưu, hồ sơ cũ được scrub, login cùng tiến trình vẫn dùng password trong RAM.
- Kết quả này không chứng minh hết leak dài hạn, không phải số đo VPS và không được nhân tuyến tính lên 100 account. Mục tiêu 100 account dưới 500/200 MB vẫn chưa nghiệm thu.

## Tối ưu vòng đời và chẩn đoán RSS online — 07/12/2026

- Sửa `CaveRuntime.ACTIVE_RUNTIMES` giữ strong reference tới engine/classloader sau logout hoặc reconnect; đóng một runtime chỉ xóa đúng runtime đó và chặn race đăng ký lại khi đang đóng. Test weak-loader hiện đăng ký Cave trước khi đóng, test hai engine xác nhận account còn sống không bị xóa khỏi coordination.
- `GearRuntime` dùng weak keys cho item inspect/skip để item đã bán, bỏ hoặc rời world không bị auto giữ lại; cooldown theo key được dọn khi hết hạn ở mỗi tick, cache/history được xóa khi đóng. Test xác nhận item cũ được GC và key hết hạn bị xóa mà không cần lookup lại.
- Item/map/skill/experience template của `GameState` được parse thành dữ liệu bất biến dùng chung theo host/port/server/bộ version; tối đa 8 bundle trong cache truy cập gần đây, session hiện dùng vẫn giữ bundle của mình. Túi đồ, nhân vật và world vẫn tách riêng. Test nhiều account cùng version chỉ tạo một bundle, version mới tạo bundle riêng.
- Giảm allocation mỗi frame: packet giữ quyền sở hữu buffer, accessor công khai vẫn trả defensive copy, đường decode nội bộ dùng buffer read-only; tái sử dụng list notice và bỏ snapshot túi đồ định kỳ không cần thiết. Giới hạn log mỗi account còn 100 dòng đầu + 300 dòng cuối, ghi chú phiên tối đa 200 dòng; thông báo urgent được gom vào nhịp ghi 10 giây thay vì render/ghi lại toàn bộ file sau mỗi tin.
- Worker menu được phép timeout sau 30 giây idle khi world/receiver đã chạy. Launcher headless mặc định `-Xmx256m`, giữ `PBE_XMX` để đổi; đây chỉ là trần heap, không phải trần RSS.
- Thêm `\memory`, `\memory gc` và mẫu `[MEMORY]` mỗi 60 giây trong `session-log.txt`: RSS/VmHWM trên Linux, heap used/committed, metaspace, class unload và thread. Đây là số đo tiến trình đang chạy, thay cho việc suy diễn RAM online từ benchmark khởi tạo offline.
- `sh build.sh test` đạt toàn bộ test Java 17 sau thay đổi. Các test vẫn là mô phỏng/unit test; **chưa live test 100 account, chưa xác nhận dưới 500 MB hoặc dưới 200 MB**. Cần đo online cùng auto trong 30–60 phút và qua reconnect/logout.

## Mồi và tìm seed thử nghiệm — 14/10/2026

- Thêm `c2` riêng từng account: giữ một đồ rác +0, đá mồi cấp 1–4 (ID 0–3) tách khỏi phần giữ cho món chính, nhận kết quả nâng rồi tách về +0.
- Tính tỷ lệ từ dữ liệu trang bị/đá, lọc từ 15 kết quả trong 10 triệu seed đầu; nhiều ứng viên thì lấy thêm kết quả, sai/không khớp thì xét khoảng cao hơn rộng 5 triệu. Một luồng nền chung, không giữ mảng hàng triệu ứng viên theo account. Lưu nhật ký CSV trong record account, không mang mô hình RNG qua reconnect. Lượt luyện đá xen vào được ghi nhận như một quan sát bổ sung, không thay thế số lượt đập mồi tối thiểu.
- Nhịp gửi nâng 5000 ms, cửa sổ tách 4000 ms; trễ/bất định thì dừng hoặc bỏ mốc, không gửi chồng. Chặn dùng/bán/bỏ món mồi và thao tác lò khác xen vào chuỗi.
- Chỉ build Java 17 và rà soát diff. **Không chạy bộ test, mô phỏng hoặc live test cho thay đổi này theo yêu cầu người dùng.** Mốc 334 assertions dưới đây là kết quả của bản trước khi thêm mồi.
- Chưa xác minh tăng tỷ lệ thành công, chưa commit/push.

## Luyện 3 viên và giới hạn trang bị — 14/10/2026

- Bỏ trần +4 của menu đập đồ riêng; dùng giới hạn thật do client trả về. Luyện đúng 3 viên cùng cấp, cần ô trống nhận kết quả; chọn/tiêu thụ đá theo mức nâng tiếp theo: +1–5 dùng tối đa đá 5, +6–8 đá 7, +9–12 đá 8, +13–14 đá 9, +15–16 đá 10. Giữ nguyên mức yên dự phòng và bảo vệ Item Nhặt.
- Build Java 17 và toàn bộ bộ kiểm thử đạt **334 assertions** (47 giao thức/session, 29 proxy, 53 PBE, 34 Auto50, 130 đập đồ, 41 CLI).
- Kiểm tra phản hồi luyện thành công và thất bại qua bộ giải mã PBE thật: tiêu thụ 3 viên, nhận đúng ID/cấp và ô túi server chỉ định. Khi trượt, giữ viên đá cùng cấp cũ; không tự giả định nhận đá cao hơn.
- Đã mở rộng nâng sang mọi trang bị thường hợp lệ đang mặc, không giới hạn ID Wanted. Kiểm tra đồ ngoài Wanted, giới hạn +16, bỏ qua đồ tân thủ dưới cấp yêu cầu 10/nhóm đồ đặc biệt, không thay đồ đang mặc bằng Wanted 3x. Wanted chỉ còn giới hạn phần nhặt/mặc bổ sung.
- Thêm `c1` cho phép nâng bình thường từ +9 lên +10 trở lên, mặc định bật theo lựa chọn mới của người dùng. Hồ sơ mới/cấu hình v1 dùng mặc định này; cấu hình v2 giữ nguyên giá trị đã lưu. Kiểm tra lựa chọn tắt chặn tháo/đập từ +9, lưu/đọc lại cả bật và tắt riêng từng tài khoản. Chuỗi phản hồi giả lập qua decoder thật kiểm tra món ngoài Wanted +9, gửi đá cấp 8, nhận trượt tụt +8 và mặc lại đúng món.
- Chạy [bài thử RNG](../tools/RngBaitExperiment.java): đối chiếu 400.000 lượt với Java Random, chọn ứng viên trong 2 triệu trạng thái khớp 15 kết quả mồi và thử 500.000 lần/kịch bản. Với đập thật 40%, chênh lệch so với đập thường là −0,077 điểm % khi không xen lượt và +0,085 điểm % khi xen 0–5 lượt; cả hai khoảng 95% chứa 0. Chưa thấy lợi ích của chiến thuật chọn seed này; chưa đưa đồ mồi/tách tự động/dự đoán seed vào auto. Xem cách chạy và giới hạn mô phỏng trong [GEAR.md](GEAR.md#kết-quả-mô-phỏng-trước-khi-tích-hợp-mồi).
- Chưa live test, chưa commit/push thay đổi này.

## Proxy SOCKS5 theo tài khoản — 13/10/2026

- Thêm proxy vào hồ sơ GUI và CLI (`\add ... --proxy ...`, `\proxy`). Lưu qua lần mở app, dùng lại khi đăng nhập/reconnect, xóa cùng account. Hồ sơ cũ không có proxy tiếp tục kết nối trực tiếp.
- Socket và user/pass thuộc từng phiên, không dùng Authenticator hoặc cấu hình SOCKS toàn tiến trình. Khi proxy từ chối xác thực/kết nối, không chuyển sang kết nối trực tiếp. Mật khẩu proxy không hiện trong chuỗi mô tả hồ sơ/trạng thái; file lưu có quyền 0600 trên POSIX và dùng schema 2 để client cũ không mở nhầm theo đường trực tiếp.
- Build Java 17 và **255 assertions** đạt: 47 giao thức/session, 29 proxy, 53 PBE, 34 Auto50, 51 đập đồ riêng, 41 CLI. Proxy giả lập kiểm tra user/pass riêng, không xác thực, tên miền server được chuyển nguyên cho proxy, phản hồi địa chỉ IPv4/IPv6/domain, đăng nhập game qua hai tunnel, ngắt một phiên, kết nối lại, từ chối xác thực và CONNECT. Đã kiểm tra lưu/đọc/xóa proxy và các lệnh CLI không in mật khẩu proxy.
- Đã build `dist/PBE-Client.jar`. Người dùng xác nhận live test qua proxy Oracle có xác thực: kết nối, nhận khóa, đăng nhập, đồng bộ data/map/skill/item và tải danh sách nhân vật thành công (trạng thái CHARACTERS). Log được cung cấp chưa xác minh vào nhân vật, chơi dài, reconnect hoặc nhiều proxy online đồng thời; chưa đo RAM nhiều proxy. Xem [cách cấu hình](../../README.md#proxy-socks5-riêng-từng-tài-khoản).

## Đập đồ riêng — 13/10/2026

- Nhánh `codex/standalone-gear` xuất phát từ main `b64c5cb`. Thêm menu thứ 18 và lệnh `dapdo` / `\dapdo`, chạy trong vòng auto PBE hiện có, không cần bật Auto50. Cài đặt bật/tắt và yên dự phòng lưu riêng từng tài khoản.
- Build Java 17 và toàn bộ kiểm thử đạt **223 assertions**: 47 giao thức/session, 53 PBE, 34 Auto50, 51 đập đồ riêng và 38 CLI. Kiểm thử kết nối chỉ dùng server giả lập localhost; không đăng nhập server thật.
- Đã kiểm tra lọc option trước Wanted, ngoại lệ Option 85/Item Nhặt, không tin cờ giữ đồ đã cache, giới hạn +4, chọn món thấp nhất, không có điều kiện bật từ cấp 30, mức dự phòng cho cả đập và luyện đá, lưu lại cấu hình và tách tài khoản.
- Gói phản hồi tháo → đập trượt → mặc lại và luyện đá chạy qua bộ giải mã PBE thật với dữ liệu giả lập. Không xóa đá khỏi túi trước xác nhận; phản hồi luyện đến sau lệnh `p` vẫn cập nhật đúng. Có kiểm tra tránh gửi lặp thao tác, bỏ qua phản hồi không liên quan và tránh nhặt lại đồ vừa bỏ mà không chặn nhầm vật phẩm khác dùng lại ID dưới đất.
- Đã build `dist/PBE-Client.jar`. Chưa live test đường về làng/thợ rèn, nhận option và chuỗi thao tác đầy đủ trên server thật; chưa đo RAM nhiều tài khoản cho tính năng này. Xem [cách bật và phạm vi live test](GEAR.md).

## Nhánh Auto50 — 12/10/2026

- Nhánh `codex/auto50-menu` xuất phát từ bản main `78c8a3c`. Build thêm ba lớp từ `AUTO50_X1.jar` vào cùng class loader, mô hình dữ liệu và lịch chạy auto PBE. Không thêm socket hoặc bộ vẽ Auto50.
- Hai JAR đầu vào được khóa SHA256; build kiểm tra đích của bảng ánh xạ tên hàm/trường PBE. Menu chính có 16 mục gốc cộng Menu Auto50; các menu NST và Auto 10/20 giữ nguyên.
- Kiểm thử Java 17 không đồ họa đạt **169 assertions**: 47 giao thức/session, 53 logic PBE, 34 Auto50 và 35 CLI. Kiểm thử session dùng server giả lập localhost; không kết nối tài khoản thật trong lượt này.
- Đã kiểm tra cấu hình Auto50 tách theo tài khoản và lưu/đọc lại; chọn phái qua CLI cập nhật trọng số; quy tắc kỹ năng lỗi không được lưu; chuỗi trống được lưu đúng.
- Đã chạy bytecode Auto50 dùng sách với slot túi PBE, đối chiếu gói bán đồ/chọn NPC, điều kiện hoàn tất cấp 50, khôi phục cài đặt PBE, dừng tác vụ đang chờ phản hồi và tránh bật lại tác vụ đã tắt sau reconnect. Phản hồi không cùng opcode/subcommand không đánh thức chờ nhầm.
- Chưa nghiệm thu chuỗi nhiệm vụ Auto50, nâng đồ, hang động, relog thực tế hoặc RAM khi nhiều tài khoản Auto50 online. Xem [hướng dẫn và bài live test](AUTO50.md).

## Bản 1.2 — 12/10/2026

- Đã đóng gói PBEClient.app 1.2.0; bản 1.1 giữ ở release/PBEClient-1.1-backup.app. JAR đóng gói khớp dist; SHA256 JAR gốc không đổi.
- Đã mở preview bằng run.command ở chế độ thường và executable đóng gói với đuôi debug; cả hai thoát thành công. Đã xem ảnh xác nhận tab Opcode vắng mặt ở chế độ thường và có ở debug. Chưa chạy launcher Windows trên Windows.
- Mặc định không thu thập log packet/event và không tạo tab Opcode. `debug` hoặc `--debug` bật lại log có che payload xác thực; launcher Mac/JAR/Windows chuyển tiếp tham số.
- Kiểm thử đạt **100 assertions**: 47 giao thức/session/GUI/debug và 53 logic gốc. Có kiểm tra đăng nhập hai phiên mô phỏng không giữ log, tab debug, giới hạn/redaction và class loader được thu hồi sau khi đóng.
- Sửa nhóm luồng giữ tham chiếu tới toàn bộ engine đã đóng; ngắt phiên cũng bỏ tham chiếu engine trong AccountSession. Nhóm luồng Java 17 tự hủy sau khi luồng cuối thoát. Kiểm tra trước sửa: 10 loader còn sống sau đóng + GC; sau sửa: 100/100 loader được thu hồi trong benchmark.
- Giao diện cập nhật mỗi 500 ms, đọc trạng thái tài khoản không sao chép toàn bộ túi đồ; chỉ lấy một snapshot chi tiết cho tài khoản đang chọn mỗi lượt. Logic game và mạng giữ nhịp riêng. Bảng debug chỉ dựng lại khi đang xem.
- Bài đo offline dùng bytecode gốc đã vá, mở menu của 100 engine độc lập, không socket, không dữ liệu server, không world tick/auto và không cửa sổ Swing. Không được xem đây là kết quả 100 tài khoản online.

| Số engine khởi tạo | Heap đang dùng (MiB) | Metaspace (MiB) | Số luồng JVM |
|---|---:|---:|---:|
| 0 | 2,25 | 1,25 | 6 |
| 1 | 5,10 | 3,52 | 7 |
| 10 | 9,58 | 15,61 | 16 |
| 50 | 29,46 | 68,96 | 56 |
| 100 | 54,16 | 135,65 | 106 |
| Đóng cả 100 và GC | 4,54 | 2,48 | 6 |

Java 17, cấu hình mặc định: RSS đỉnh cả tiến trình **311.058.432 byte (~311 MB / 297 MiB)**. Heap trong bảng được đo sau GC; RSS đỉnh bao gồm cả lúc khởi tạo. Activity Monitor có cách tính bộ nhớ khác, không đối chiếu trực tiếp với heap hoặc RSS đỉnh.

Thử riêng `-Xms16m -Xmx256m -XX:+UseSerialGC`: RSS đỉnh 293.265.408 byte (~293 MB), giảm khoảng 6% ở bài offline này. Chưa áp dụng vào launcher: chưa đo độ trễ auto/live, heap committed sau đóng còn cao hơn cấu hình mặc định. `-Xmx` chỉ giới hạn heap, không giới hạn tổng RAM tiến trình.

Chạy lại sau `sh build.sh test`, từ thư mục client-gui:

~~~sh
/usr/bin/time -l java -Djava.awt.headless=true -cp build/classes:build/test-classes pbe.MemoryBenchmark 100
~~~

Mục tiêu 100 tài khoản / 500 MB chưa được xác minh. Cần người dùng đo bản 1.2 ở 1, 5, 10 tài khoản thật với cùng loại auto trong 15–30 phút, rồi ngắt/vào lại để kiểm tra RAM có ổn định. Nếu tăng vượt ngân sách, ưu tiên chia sẻ template bất biến theo server/phiên bản và giảm phần logic bị nhân bản; socket, khóa, trạng thái nhân vật, tác vụ và cài đặt vẫn phải riêng.

## Bản 1.1 — 12/10/2026

- Đã đóng gói PBEClient.app 1.1.0; executable chạy preview thành công, JAR trong app khớp dist. Bản 1.0 được giữ ở release/PBEClient-1.0-backup.app.
- Có tab Menu client, menu NST, Auto 10/20, form gốc và các kênh chat. Danh mục tra lệnh gồm 97 tiền tố từ A.f.
- Kiểm thử cuối đạt **91 assertions**: 39 cho giao thức/session/chat và 52 cho logic gốc.
- Bộ kiểm thử logic chạy bytecode thật của PBE72_X1, kiểm tra menu, form, lưu/khôi phục, tách class loader và dừng luồng theo tài khoản.
- Image chỉ giữ hai số nguyên kích thước; Canvas/Graphics không tạo bitmap và không vẽ game. Chưa đo RSS/CPU với 5–10 tài khoản thật; không đưa ra cam kết MB/tài khoản.
- Live cuối: ONLINE; LEGACY_MODEL_MATCH=true. Mô hình nhân vật gốc khớp GUI sau khi tải dữ liệu. Lần chẩn đoán cuối chặn toàn bộ gói tự gửi của logic gốc.
- Lần thử tương thích đầu tiên có các gói khởi tạo tự động của client gốc (chọn skill, yêu cầu dữ liệu và cập nhật vị trí). Không thử hang động, PK hoặc các tác vụ dài trong lần đó.
- preview-menu.png và preview-cave.png được render và kiểm tra trực quan: tài khoản mô phỏng, menu/form thực từ JAR; không phải ảnh phiên live.

### Nghiệm thu live cần người dùng

1. Mở hai tài khoản khác nhau, vào nhân vật.
2. Ở A, sửa KC Nhặt hoặc thông số kích yên; kiểm tra B giữ giá trị riêng.
3. Thử hd/cd/ky để mở, lưu và mở lại form; thử thêm/xóa một tên trong danh sách PK hoặc chặn spam.
4. Ở vị trí phù hợp, bật một auto đang dùng thực tế, kiểm tra trạng thái, rồi dùng p để dừng. Chỉ bật hang động/PK/nhặt-lọc khi đã chọn đúng cấu hình tài khoản đó.
5. Ngắt A, xác nhận B tiếp tục chạy. Mở lại A để kiểm tra cài đặt còn đúng.
6. Gửi tên menu/lệnh, hành vi mong đợi và log của phiên nếu có lỗi. Không gửi mật khẩu.

Reconnect thuộc hồ sơ GUI; các lệnh mở màn hình ngoài menu mod (shop/rương/giao dịch...) chưa có GUI đầy đủ. Không coi việc dispatch được lệnh là đã nghiệm thu mọi tác vụ.

## Bản nền 1.0 — 11/10/2026

## Build

- JDK 17: biên dịch thành công, tạo dist/PBE-Client.jar.
- macOS app-image: đóng gói thành công, kèm runtime java.desktop và java.logging cùng các module phụ thuộc.
- Chạy executable trong app đóng gói ở chế độ preview: exit code 0, tạo được ảnh giao diện.
- Hash JAR trong app và JAR trong dist trùng nhau tại lần kiểm tra.
- Bản Windows chưa chạy thử; chưa có bài kiểm tra cài đặt trên máy sạch.

## Tự động: 36 assertions đạt

Các nhóm đã chạy:

- Byte chuẩn của gói di chuyển và vector XOR độc lập với encoder.
- Frame bị chia thành từng byte; EOF giữa frame; độ dài quá giới hạn.
- Payload 0, 32767, 32768, 65535 byte và tính liên tục của bộ đếm XOR.
- Khôi phục khóa handshake, modified UTF-8 với tiếng Việt/null/surrogate.
- Hai hồ sơ lưu độc lập, tên tiếng Việt, một file hỏng không làm mất hồ sơ khác.
- Che payload xác thực trước khi giữ trong log, giới hạn bộ đệm.
- Hai socket đồng thời dùng khóa khác nhau, xác thực và vào hai nhân vật khác nhau.
- Dùng đồ của A thay đổi túi A theo phản hồi, không thay đổi túi B.
- Sửa reconnect của A không thay đổi cấu hình B.
- Ngắt/kết nối lại A không ngắt B; generation cũ không gửi được lệnh.
- Ngăn đăng nhập trùng tài khoản; xử lý xác thực bị từ chối và hủy phiên đang chờ.
- Gói chat bản đồ có ID dạng int và một chuỗi UTF.

Các assertion này kiểm chứng trên server mô phỏng được xây dựng theo source tham chiếu. Chúng không thay thế kiểm thử toàn bộ hành vi server thật.

## Live: kết quả cuối ONLINE

Server: nj4.teamobi.com:14444, dùng tài khoản do người dùng cung cấp. Không lưu mật khẩu hoặc transcript xác thực trong repo.

Đã quan sát:

1. TCP kết nối được khi chạy ngoài sandbox.
2. Handshake -27 nhận được.
3. CLIENT_INFO và LOGIN được gửi, server trả UPDATE_VERSION.
4. Tải được bốn nhóm dữ liệu. Payload quan sát, gồm byte subcommand:
   - UPDATE_DATA: 80.556 byte.
   - UPDATE_MAP: 17.177 byte.
   - UPDATE_SKILL: 41.077 byte.
   - UPDATE_ITEM: 81.793 byte.
5. Gửi CLIENT_OK và nhận danh sách gồm hai nhân vật.
6. Chọn nhân vật đầu tiên, nhận ME_LOAD_ALL và MAP_INFO.
7. Túi đồ có chín ô đang có vật phẩm; trạng thái chuyển ONLINE.
8. Tiếp tục nhận cập nhật HP và chat trong khoảng năm giây, không lỗi decode trong lần kiểm tra cuối.
9. Kết thúc công cụ chẩn đoán và đóng socket.

Ở lần thử trước đã tìm ra lỗi decode CHAT_MAP do nhầm int characterId với chuỗi người gửi. Lỗi được sửa theo MapService.chat và bổ sung vào server mô phỏng trước lần kiểm tra cuối.

Không gửi lệnh dùng đồ, mua bán, giao dịch, đánh quái hoặc di chuyển trong bài live. Hành vi tự diễn ra của thế giới game trong lúc nhân vật online không phải thao tác từ GUI.

## Kiểm tra giao diện

- Đã render và xem ảnh màn hình trống, màn hình có hai phiên mô phỏng online và màn hình từ runtime đóng gói.
- Ảnh preview-demo.png có nhãn dữ liệu mô phỏng, không phải ảnh hai tài khoản thật.
- Kiểm tra bố cục, tên tiếng Việt, bảng tài khoản, trạng thái, số liệu và các nút.
- Chưa điều khiển bằng chuột/phím trong phiên desktop thật để nghiệm thu toàn bộ tương tác; người dùng có thể chạy app để kiểm tra trải nghiệm.

## Cần kiểm tra tiếp trên máy người dùng

1. Thêm hai tài khoản thật khác nhau, đăng nhập đồng thời trong hạn mức server.
2. Chọn từng tài khoản và xác nhận đúng tên nhân vật, HP/MP, tiền và túi đồ.
3. Đổi cài đặt của A rồi mở B, ngắt A trong khi B online.
4. Thử một thao tác được chọn chủ động như dùng một vật phẩm phù hợp, sau khi đối chiếu dữ liệu đúng.
5. Nếu có lỗi, xuất log của tài khoản đó; không gửi lại mật khẩu trong log.

Chưa nghiệm thu chuyển toàn bộ chức năng client gốc. Phần còn thiếu được liệt kê trong README và kế hoạch dự án.
