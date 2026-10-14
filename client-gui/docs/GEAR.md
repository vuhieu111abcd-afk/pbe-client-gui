# Đập đồ riêng · Lọc rồi nâng +4

Menu này chạy kèm tác vụ auto đang bật trong cùng tài khoản PBE, không cần chạy Auto50. Cấu hình bật/tắt và yên giữ lại lưu riêng từng tài khoản, độc lập với cài đặt Auto50. Không tạo thêm socket, luồng thường trực hoặc đồ họa game.

## Bật trong CLI hoặc GUI

Sau khi đăng nhập và vào nhân vật, chọn tài khoản rồi mở form:

```text
\select 0
dapdo
\set c0 on
\set t0 10000
\save
```

`\dapdo` cũng mở cùng form. Trong GUI: **Menu client → Menu chính → Đập đồ riêng · Lọc rồi nâng +4**.

Tiếp theo bật auto bạn đang dùng, ví dụ `ts`. Nếu auto đã chạy thì cài đặt có hiệu lực trong vòng xử lý tiếp theo. Chỉ bật menu mà chưa bật tác vụ auto sẽ không gửi thao tác đồ.

- `c0`: chạy kèm auto đang bật.
- `t0`: yên giữ lại, mặc định và tối thiểu **10.000**; có thể đặt cao hơn.
- `p`: dừng tác vụ auto và dừng các thao tác đập mới. Cờ bật menu vẫn được lưu; bật auto lại thì chức năng tiếp tục.
- `\messages`: xem các bước đang chờ server hoặc lý do tạm dừng.

Để tắt chức năng, mở `dapdo`, đặt `\set c0 off`, rồi lưu. Khi còn thao tác chưa xác nhận hoặc món đang tháo để đập, cần kết thúc bước đó trước khi tắt menu; có thể dùng `p` để dừng ngay. Nếu server không phản hồi, đăng nhập lại để đồng bộ túi đồ trước khi tiếp tục.

## Lọc trước, chọn Wanted sau

Vật phẩm dưới đất chưa có đủ option để đánh giá. Bot nhặt vào túi, yêu cầu thông tin chi tiết, rồi mới quyết định giữ/bỏ/bán và xét mặc. Chỉ trùng ID Wanted không được bỏ qua bước lọc.

1. **Item Nhặt** bảo vệ ID khỏi bán/bỏ. Đây là danh sách riêng với **Item Del**. Đồ đã nâng cấp được giữ. Đồ chưa có đủ thông tin sẽ chờ phản hồi, không tự đoán là rác.
2. **Option 85** được giữ, kể cả món có giá 5 yên.
3. Với đồ chưa nâng cấp không thuộc các ngoại lệ trên: món rác giá 5 yên được bỏ nếu không khóa; món rác còn lại được bán ở làng/trường. Đồ khóa không bị vứt xuống đất. Không nhặt lại ngay món vừa bị bộ lọc bỏ.
4. Tiêu chuẩn option dùng các hàm kiểm tra gốc của PBE: cần category 2; vũ khí cần option 0, 1, một trong 8/9 và 10; các loại trang bị khác cần option 6, 7 và ít nhất hai dòng category 0; type 8 cần thêm option 16. Đồ type 29–32 có giá được giữ; giá bằng 0 không thuộc ngoại lệ này.
5. Những món qua lọc mới được xét vào **bộ Wanted 3x gốc**: 9 món theo giới tính và vũ khí theo phái hiện tại của nhân vật. ID Item Nhặt không tự biến một món ngoài bộ này thành mục tiêu đập.

Không có điều kiện nhân vật phải đạt cấp 30 để bật hoặc xử lý. Tuy nhiên, **mặc trang bị vẫn phải đạt cấp yêu cầu của món đồ**; menu không vượt qua điều kiện mặc đồ của server. Phái được lấy từ nhân vật, không lấy từ ô chọn phái của Auto50.

## Đập và luyện đá

- Chọn món Wanted đạt bộ lọc đang mặc có cấp nâng thấp nhất, dừng ở `min(+4, giới hạn món đồ)`.
- Chỉ tháo để đập khi đủ chỗ trong túi, đủ điểm đá và `yên − 2 × phí đập ≥ yên giữ lại`. Mỗi lần gửi một lượt đập, chờ phản hồi, rồi mặc lại kể cả khi trượt. Lượt sau kiểm tra lại tài nguyên và mục tiêu.
- Dùng đá ID 0–4 làm nguyên liệu theo điểm đá của client. Đá trong Item Nhặt không bị tiêu thụ bởi chức năng này.
- Luyện đúng 4 viên cùng cấp, từ cấp 1–4 lên cấp kế tiếp; chỉ luyện nếu sau phí luyện vẫn còn đủ mức yên giữ lại.
- Khi túi còn tối đa 5 ô và cần xử lý đồ/đá, dùng đường về làng của auto. Nếu làng/trường hiện tại không có thợ rèn, đi Map 22. Sau khi xử lý xong, trả quyền điều khiển cho tác vụ auto ban đầu.
- Khi chật túi và không đủ điều kiện đập/luyện, chỉ bán đá thấp nhất trong **cấp 1–2**. Không bán đá cấp 5 trở lên để xả túi; đá cấp 3–4 được dành cho luyện. “Giữ đá” là không bán/bỏ; đá đủ điều kiện vẫn có thể dùng làm nguyên liệu nâng đồ.

Trong lúc chức năng đang quản lý đồ, bộ lọc/luyện đá nền PBE và phần trang bị Auto50 được nhường cho quy trình này để tránh hai bên cùng xử lý. Tùy chọn gốc không bị ghi đè.

Không gửi lặp thao tác phá hủy khi chưa có phản hồi. Quá 10 giây chưa xác nhận, chức năng tạm dừng và báo trong `\messages`. Phản hồi luyện đá đến sau khi gõ `p` vẫn được cập nhật vào túi; không gửi lượt luyện mới. Mức dự phòng chỉ áp dụng cho đập/luyện của menu này, không phải ngân sách chung cho mua máu, thức ăn hay thao tác thủ công.

## Phạm vi kiểm thử

`sh build.sh test` chạy kiểm thử offline: bộ lọc option, ngoại lệ giữ đồ, Wanted, giới hạn +4, yên dự phòng, cấu hình hai tài khoản, gói bỏ/mặc đồ, phản hồi tháo → đập trượt → mặc lại và luyện đá đến sau khi dừng. Các phản hồi đập/luyện chạy qua bộ giải mã PBE thật với dữ liệu giả lập.

Cần live test đường về làng/thợ rèn, nhận option và toàn bộ chuỗi thao tác trên server đang chơi. Thử trên một tài khoản trước; nếu kẹt, gửi `\status`, `\messages`, ID món đồ và bước mong đợi. Chưa có số đo RAM/100 tài khoản cho menu này.
