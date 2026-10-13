# Auto50 trong phiên PBE

Nhánh thử nghiệm: `codex/auto50-menu`. Ghép bộ xử lý Auto50 của `AUTO50_X1.jar` vào lõi PBE đang dùng. CLI và Swing GUI cùng mở được menu này. Auto50 dùng chung kết nối, nhân vật, bản đồ, túi đồ và lịch chạy auto của PBE; không mở thêm một client cho mỗi tài khoản.

Mỗi tài khoản vẫn có cấu hình và tiến độ Auto50 riêng. Bật Auto50 thay tác vụ auto hiện tại của tài khoản đang chọn. Khi dừng, Auto50 khôi phục những thiết lập PBE mà nó tạm thay đổi: thức ăn, luyện đá, cộng điểm và nhóm. Điều kiện hoàn tất gốc là đạt cấp 50 và qua nhiệm vụ 32; chưa nghiệm thu toàn bộ quá trình này trên server thật.

## Build và mở

Từ thư mục `client-gui`, dùng Java 17 và Python 3:

```sh
sh build.sh
./run-headless.sh
```

Build cần cả `PBE72_X1.jar` và `AUTO50_X1.jar` ở thư mục gốc repo. Hai bản JAR được kiểm tra SHA256 để tránh ghép nhầm tên hàm của phiên bản khác. Sau build, chạy chỉ cần `dist/PBE-Client.jar` và Java.

Swing GUI: `./run.command --gui`. Trong tab **Menu client**, mở **Menu chính → Menu Auto50 → Cài đặt Auto50**. Sau khi lưu, chọn **Chạy Auto50**. Dùng **Tắt Auto50** hoặc nút **Tắt Auto (p)** để dừng.

## Dùng trong CLI

Đăng nhập và vào nhân vật trước, rồi chọn tài khoản cần điều khiển:

```text
\select 0
\auto50
```

Menu Auto50 có ba mục:

| Số | Chức năng |
|---|---|
| 0 | Cài đặt Auto50 |
| 1 | Chạy hoặc tắt Auto50 |
| 2 | Quay lại menu PBE |

Có thể gõ `cd50` để vào thẳng form cài đặt. Ví dụ chọn phái Tiêu, giữ lại 10.000 yên và chạy:

```text
cd50
\set c9 on
\set t5 10000
\save
auto50 on
```

| Lệnh | Công dụng |
|---|---|
| `\auto50` | Mở menu Auto50 |
| `cd50` hoặc `auto50` | Mở form cài đặt |
| `auto50 on` | Bật Auto50; đang chạy thì giữ nguyên |
| `as50` | Đảo trạng thái chạy/dừng |
| `auto50 off` | Dừng Auto50 |
| `p` | Dừng auto hiện tại, bao gồm Auto50 |
| `\status` | Xem tài khoản và tác vụ đang chạy |
| `\messages` | Xem tối đa 150 thông báo client gần nhất của tài khoản đang chọn |

Các lệnh này chỉ tác động lên tài khoản được chọn. Ví dụ `\select 1`, `cd50`, chỉnh và lưu để cấu hình tài khoản thứ hai; tài khoản thứ nhất vẫn tiếp tục chạy.

## Các ô cài đặt

Tên tùy chọn được giữ theo client Auto50. Bật/tắt bằng `\set c0 on` hoặc `\set c0 off`, thay số trường tương ứng:

| Trường | Tùy chọn |
|---|---|
| `c0` | Nhặt trang bị + đập đồ |
| `c1` | Cộng tiềm năng |
| `c2` | Cộng kỹ năng |
| `c3` | Login lại khi lên level |
| `c4` | Xong NV sẽ tự sát |
| `c5` | Auto thức ăn theo cấp |
| `c6` | Bán đá khi không đập đồ |
| `c7` | Dùng lệnh bài hang động |
| `c8`…`c13` | Chọn một phái: Kiếm, Tiêu, Kunai, Cung, Đao, Quạt |

Chọn phái bằng `\set c9 on` chẳng hạn. Chỉ chọn một phái; muốn đổi, bật phái khác. Chọn phái sẽ điền lại tỷ lệ tiềm năng mặc định của client gốc, vì vậy hãy chọn phái **trước** khi sửa tỷ lệ riêng.

| Trường | Giá trị |
|---|---|
| `t0` | Tỷ lệ Sức mạnh |
| `t1` | Tỷ lệ Thân pháp |
| `t2` | Tỷ lệ Thể lực |
| `t3` | Tỷ lệ Chakra |
| `t4` | Quy tắc cộng kỹ năng; trống = tự chọn theo logic gốc |
| `t5` | Số yên giữ lại khi đập đồ |

Bốn ô tiềm năng là trọng số, không phải bắt buộc cộng thành 100. Mỗi ô nhận 0–100; khi bật cộng tiềm năng, tổng phải lớn hơn 0. Yên giữ lại không được âm.

Chuỗi kỹ năng mặc định: `10-10,15,25;30-30,35,40;50-50,60`. Chuỗi được kiểm tra bằng bộ phân tích gốc; sai định dạng thì báo lỗi và giữ form để sửa. Muốn để trống:

```text
\set t4 ""
\save
```

Tùy chọn mua thức ăn, dùng vật phẩm, bán đá và đập đồ thực hiện hành động thật bằng tài sản của nhân vật theo logic Auto50. Mức yên giữ lại thuộc logic đập đồ, không phải giới hạn chi tiêu chung cho mọi hoạt động.

## Đăng nhập lại và nhiều tài khoản

- Tùy chọn `c3` giữ nhãn gốc. Trong mã gốc, yêu cầu login lại được phát sau một đợt xử lý cộng kỹ năng; không có nghĩa cứ tăng cấp là lập tức ngắt phiên.
- Yêu cầu này đóng phiên cũ, chờ 3 giây rồi đăng nhập lại bằng thông tin đang giữ trong RAM, chọn lại đúng nhân vật và tiếp tục Auto50 sau khi tải xong dữ liệu. Không giữ hai socket cho cùng tài khoản.
- Nếu Auto50 yêu cầu relog lần nữa trong vòng 60 giây, phiên chuyển sang **Cần xử lý** để tránh lặp đăng nhập. Kiểm tra cộng kỹ năng và thông báo client.
- Mất kết nối thông thường vẫn theo tùy chọn reconnect và số lần thử của hồ sơ. Nếu Auto50 đang chạy, tác vụ được tiếp tục khi reconnect thành công. Đổi nhân vật ưu tiên sẽ không mang Auto50 của nhân vật cũ sang nhân vật mới.
- `p`, `auto50 off`, logout và đóng app không tự bật lại Auto50. Sau khi khởi động lại app, vẫn cần đăng nhập và bật tác vụ chủ động.
- Cấu hình nằm cùng vùng cài đặt riêng của tài khoản: `~/.pbe-client/client-settings/<UUID>/`. Mật khẩu không được ghi vào file.

## Kiểm thử và phần cần live test

Chạy `sh build.sh test`. Kiểm thử offline kiểm tra menu/form, chọn phái trong CLI, cấu hình riêng giữa hai tài khoản, lưu/đọc lại, gói dùng đồ/bán đồ/chọn NPC, điều kiện hoàn tất cấp 50, dừng khi đang chờ phản hồi và trạng thái tiếp tục sau reconnect. Build còn kiểm tra các ánh xạ tên hàm/trường có tồn tại trong PBE.

Những kiểm thử này chưa chứng minh toàn bộ đường đi, đánh quái, hội thoại nhiệm vụ, chọn phái, nâng đồ và hang động tương thích với server thật. Khi thử live:

1. Vào một nhân vật đang làm nhiệm vụ dưới cấp 50; mở `cd50`, chọn phái và tùy chọn mong muốn, lưu rồi bật `auto50 on`.
2. Theo dõi nhiệm vụ, bản đồ, túi đồ và tiền; thử `p` rồi bật lại để kiểm tra dừng/chạy.
3. Chạy hai tài khoản với cấu hình khác nhau; dừng một tài khoản và xác nhận tài khoản còn lại tiếp tục.
4. Thử chức năng login lại khi có đợt cộng kỹ năng; xác nhận vào lại đúng nhân vật và tiếp tục tác vụ.
5. Nếu kẹt, lấy `\status` và `\messages`, kèm cấp, nhiệm vụ/bước đang làm và hành vi mong đợi. Cần log chi tiết thì mở lại bằng `./run-headless.sh debug`, tái hiện lỗi rồi xem `\messages`. Không cần gửi mật khẩu.

## Cách ghép và RAM

Build chỉ lấy ba lớp thực thi của Auto50: tác vụ, hỗ trợ cấu hình/điểm/túi đồ và xử lý trang bị. Các tham chiếu được ánh xạ vào mô hình PBE; những khác biệt nhỏ của giao thức đi qua `Auto50Bridge`. Không nạp controller, socket, màn đăng nhập, bộ vẽ hoặc logger ghi file của Auto50. Form cài đặt dùng chung bộ dựng form hiện có.

Không thêm luồng thường trực dành riêng cho Auto50. Cấu hình được nạp khi tài khoản mở/chạy Auto50. Chưa đo RAM của nhiều tài khoản đang chạy Auto50 thật; kết quả RAM PBE trước đây không phải số đo cho nhánh này.
