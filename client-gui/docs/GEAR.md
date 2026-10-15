# Đập đồ riêng · Lọc và nâng trang bị

Menu này chạy kèm tác vụ auto đang bật trong cùng tài khoản PBE, không cần chạy Auto50. Cấu hình bật/tắt và yên giữ lại lưu riêng từng tài khoản, độc lập với cài đặt Auto50. Không tạo thêm socket, luồng thường trực hoặc đồ họa game.

## Bật trong CLI hoặc GUI

Sau khi đăng nhập và vào nhân vật, chọn tài khoản rồi mở form:

```text
\select 0
dapdo
\set c0 on
\set c1 on
\set t0 10000
\save
```

`\dapdo` cũng mở cùng form. Trong GUI: **Menu client → Menu chính → Đập đồ riêng · Lọc và nâng trang bị**.

Tiếp theo bật auto bạn đang dùng, ví dụ `ts`. Nếu auto đã chạy thì cài đặt có hiệu lực trong vòng xử lý tiếp theo. Chỉ bật menu mà chưa bật tác vụ auto sẽ không gửi thao tác đồ.

- `c0`: chạy kèm auto đang bật.
- `t0`: yên giữ lại, mặc định và tối thiểu **10.000**; có thể đặt cao hơn.
- `c1`: cho phép nâng từ **+9 lên +10 trở lên theo tỷ lệ bình thường của game, không dùng mồi**. Mặc định bật cho hồ sơ mới và cài đặt cũ chưa có trường này. Nếu đã lưu lựa chọn tắt, app giữ nguyên; dùng `\set c1 on` rồi lưu để bật lại. Khi tắt, bot không tháo/đập món từ +9 trở lên, vẫn xử lý các món thấp hơn và luyện đá. Đây không phải nút bật dò seed.
- `c2`: mồi thử nghiệm từ **+9 → +10 trở lên**, mặc định tắt. Khi bật, chế độ mồi được ưu tiên ở các mốc này; `c1` không khiến bot bỏ qua mồi để đập thường. Chi tiết bên dưới.
- `p`: dừng tác vụ auto và dừng các thao tác đập mới. Cờ bật menu vẫn được lưu; bật auto lại thì chức năng tiếp tục.
- `\messages`: xem các bước đang chờ server hoặc lý do tạm dừng.

Để tắt chức năng, mở `dapdo`, đặt `\set c0 off`, rồi lưu. Khi còn thao tác chưa xác nhận hoặc món đang tháo để đập, cần kết thúc bước đó trước khi tắt menu; có thể dùng `p` để dừng ngay. Nếu server không phản hồi, đăng nhập lại để đồng bộ túi đồ trước khi tiếp tục.

## Lọc trước, chọn Wanted sau

Vật phẩm dưới đất chưa có đủ option để đánh giá. Bot nhặt vào túi, yêu cầu thông tin chi tiết, rồi mới quyết định giữ/bỏ/bán và xét mặc. Chỉ trùng ID Wanted không được bỏ qua bước lọc.

1. **Item Nhặt** bảo vệ ID khỏi bán/bỏ. Đây là danh sách riêng với **Item Del**. Đồ đã nâng cấp được giữ. Đồ chưa có đủ thông tin sẽ chờ phản hồi, không tự đoán là rác.
2. **Option 85** được giữ, kể cả món có giá 5 yên.
3. Với đồ chưa nâng cấp không thuộc các ngoại lệ trên: món rác giá 5 yên được bỏ nếu không khóa; món rác còn lại được bán ở làng/trường. Đồ khóa không bị vứt xuống đất. Không nhặt lại ngay món vừa bị bộ lọc bỏ.
4. Tiêu chuẩn option dùng các hàm kiểm tra gốc của PBE: cần category 2; vũ khí cần option 0, 1, một trong 8/9 và 10; các loại trang bị khác cần option 6, 7 và ít nhất hai dòng category 0; type 8 cần thêm option 16. Đồ type 29–32 có giá được giữ; giá bằng 0 không thuộc ngoại lệ này.
5. Những món nhặt qua lọc vẫn được xét vào **bộ Wanted 3x gốc** để mặc bổ sung: 9 món theo giới tính và vũ khí theo phái hiện tại của nhân vật. Không thay món hợp lệ đang mặc bằng đồ Wanted nhặt được. Phần nâng cấp xét **mọi trang bị hợp lệ đang mặc**, không yêu cầu ID Wanted; đồ ngoài Wanted nằm trong túi không tự được chọn mặc hoặc nâng.

Không có điều kiện nhân vật phải đạt cấp 30 để bật hoặc xử lý. Tuy nhiên, **mặc trang bị vẫn phải đạt cấp yêu cầu của món đồ**; menu không vượt qua điều kiện mặc đồ của server. Phái được lấy từ nhân vật, không lấy từ ô chọn phái của Auto50.

## Đập và luyện đá

- Chọn trang bị hợp lệ đang mặc có cấp nâng thấp nhất, dừng ở giới hạn thật của món đồ, không còn trần +4. Xét trang bị thường type 0–9 có cấp yêu cầu từ 10; bỏ qua nhóm đặc biệt như thú cưỡi/đồ thần. Đồ 3x vẫn tối đa +8; đồ cấp yêu cầu 40–49 tối đa +12, 50–59 tối đa +14, từ 60 tối đa +16. Từ +9 lên +10 trở lên: dùng mồi nếu `c2` bật; nếu không, chỉ nâng bình thường khi `c1` bật.
- Chỉ tháo để đập khi đủ chỗ trong túi, đủ điểm đá và `yên − 2 × phí đập ≥ yên giữ lại`. Mỗi lần gửi một lượt đập, chờ phản hồi, rồi mặc lại kể cả khi trượt. Lượt sau kiểm tra lại tài nguyên và mục tiêu. Nhịp gửi nâng đồ đặt 5.000 ms; chờ phản hồi, chưa sẵn sàng thì bỏ mốc, không gửi bù dồn.
- Dùng đá trong giới hạn cấp của lần nâng tiếp theo theo bảng dưới, tối đa 18 viên mỗi lượt đập. ID đá bằng cấp đá trừ 1. Đá trong Item Nhặt không bị tiêu thụ bởi chức năng này.
- Luyện đúng **3 viên cùng cấp** lên cấp kế tiếp, đến trần đá của món mục tiêu; chỉ luyện nếu còn ô nhận kết quả và sau phí luyện vẫn còn đủ mức yên giữ lại. Theo source server hiện có, 3 viên tương ứng tỷ lệ 75%; trượt thì nhận lại 1 viên cùng cấp cũ. Client cập nhật đúng cấp và ô túi mà server thực tế trả về.
- Khi túi còn tối đa 5 ô và cần xử lý đồ/đá, dùng đường về làng của auto. Nếu làng/trường hiện tại không có thợ rèn, đi Map 22. Sau khi xử lý xong, trả quyền điều khiển cho tác vụ auto ban đầu.
- Khi chật túi và không đủ điều kiện đập/luyện, chỉ bán đá thấp nhất trong **cấp 1–2**. Không bán đá cấp 5 trở lên để xả túi; đá cấp 3–4 được dành cho luyện. “Giữ đá” là không bán/bỏ; đá đủ điều kiện vẫn có thể dùng làm nguyên liệu nâng đồ.

Trong lúc chức năng đang quản lý đồ, bộ lọc/luyện đá nền PBE và phần trang bị Auto50 được nhường cho quy trình này để tránh hai bên cùng xử lý. Tùy chọn gốc không bị ghi đè.

| Mức nâng muốn đạt | Cấp đá tối đa được luyện/dùng | ID đá tối đa |
|---|---:|---:|
| +1 đến +5 | 5 | 4 |
| +6 đến +8 | 7 | 6 |
| +9 đến +12 | 8 | 7 |
| +13 đến +14 | 9 | 8 |
| +15 đến +16 | 10 | 9 |

Ví dụ: món +5 chuẩn bị lên +6 cho phép đá cấp 7; món +8 chuẩn bị lên +9 cho phép đá cấp 8. Trần được tính theo món thấp nhất đang được chọn nâng. Khi không còn mục tiêu, chỉ luyện đến đá cấp 5 như trước. Nâng cấp cao có thể tụt cấp khi trượt theo luật server; menu hiện không tự thêm bảo hiểm.

Không gửi lặp thao tác phá hủy khi chưa có phản hồi. Quá 10 giây chưa xác nhận, chức năng tạm dừng và báo trong `\messages`. Phản hồi luyện đá đến sau khi gõ `p` vẫn được cập nhật vào túi; không gửi lượt luyện mới. Mức dự phòng chỉ áp dụng cho đập/luyện của menu này, không phải ngân sách chung cho mua máu, thức ăn hay thao tác thủ công.

## Mồi thử nghiệm, lọc seed và tách đá

Bật trong form `dapdo`:

```text
\set c0 on
\set c2 on
\set t0 10000
\save
```

Sau đó bật tác vụ auto như `ts`. GUI có checkbox **Mồi từ +9 lên +10 trở lên · thử nghiệm** trong cùng form. Cờ và yên dự phòng lưu riêng account; cấu hình cũ được đọc lại và mặc định không bật mồi. Tắt `c2` để trở lại nâng bình thường theo `c1`; cần chờ thao tác đang gửi hoàn tất trước khi đổi chế độ. `p` dừng lượt gửi tiếp theo, phản hồi đã gửi vẫn được nhận.

Quy trình:

1. Chọn ngẫu nhiên một món **đồ rác +0** trong túi đã có đủ thông tin, thuộc trang bị thường nâng được. Không lấy đồ Option 85/Item Nhặt/đồ tốt hoặc các ID cấm tách 1117, 2012, 2013. Gắn cờ theo đúng đối tượng món đồ trong phiên; giữ khỏi bộ lọc, tự mặc và gói dùng/bán/bỏ. Không đánh dấu cả template ID để tránh giữ nhầm mọi món cùng loại. Cờ theo phiên đăng nhập; reconnect chọn lại, không đoán danh tính món cũ theo ID/ô túi.
2. Khi món chính đang mặc cần nâng từ +9 trở lên, giữ riêng bộ đá đủ cho một lượt nâng món chính theo cách chọn đá hiện có. Mồi dùng **một viên** ngoài phần đã giữ, theo thứ tự **ID 0 → 1 → 2 → 3** (tức đá cấp 1–4). Đá thuộc Item Nhặt vẫn không được dùng. Không gửi mồi nếu thiếu đá chính, đá mồi, ô nhận đá tách hoặc `yên − phí mồi − 2 × phí món chính < mức giữ lại`. Chừa thêm một ô ngoài số ô cần nhận đá tách để tháo món chính.
3. Tính tỷ lệ từng lượt từ tổng điểm các viên thực tế và bảng điểm nâng của nhóm trang bị/cấp hiện tại; áp dụng trần tỷ lệ client nhận từ server và quy tắc −1 ở cấp hiện tại +14/+15 trong source. Không dùng lượng và không gán cứng 25% hoặc 70%. Đây là tỷ lệ **tính phía client**; phản hồi nâng chỉ cho biết kết quả/cấp mới, không gửi lại tỷ lệ hay số RNG.
4. Gửi nâng đồ mồi, chờ kết quả opcode 21. Trượt thì tiếp tục dùng món +0. Thành công thì mở menu tách của NPC 6, gửi opcode 22 cho chính món mồi +1, chờ xác nhận về +0 và nhận đá đúng các ô server trả. Kiểm tra ô nhận còn trống và tổng điểm trả về trước khi đưa phản hồi vào decoder. Đá tách có thể gồm ID 0 và được dùng lại làm mồi theo thứ tự ID 0→3 (cấp 1→4); không giả định tách sẽ trả đúng cấp viên đã dùng.
5. Sau ít nhất **15 kết quả đập mồi đã xác nhận**, xét mọi đối số khởi tạo `new Random(seed)` trong **[0, 10.000.000)**. Một seed khớp khi mọi số `nextInt(100)` liên tiếp của nó thỏa `roll < tỷ lệ` đúng với kết quả từng lượt. Mô hình cố ý bỏ qua các lượt RNG server xen ngang theo yêu cầu thử nghiệm.
6. Nhiều seed khớp: mồi thêm một lượt rồi lọc lại toàn bộ khoảng đang xét với toàn bộ lịch sử. Không có seed khớp: chuyển sang **[10.000.000, 15.000.000)**, rồi các khoảng tiếp theo rộng 5 triệu. Đúng một seed khớp trong khoảng: dùng ngay trạng thái sau lịch sử để dự đoán lượt tiếp, không cần thêm lượt xác nhận. Seed hiển thị bằng số thập phân, không giới hạn độ dài 7–8 ký tự.
7. Nếu số dự đoán **nhỏ hơn** tỷ lệ món chính thì tháo/nâng/mặc lại món chính; nếu không thì gửi một lượt mồi để xả. Mỗi kết quả mồi, **món chính và luyện đá xen vào do menu này gửi** đều được đưa vào lịch sử và tiến trạng thái ứng viên. Nếu kết quả trái dự đoán, loại ứng viên và tìm ở khoảng cao hơn, giữ cả kết quả mới. Không gửi trước hàng loạt lượt xả mà chưa nhận phản hồi.

Thời gian:

- Dùng đồng hồ đơn điệu để đặt mốc gửi opcode 21 cách lượt trước ít nhất **5.000 ms**. Chuẩn bị menu/tách trong lúc chờ. Khi quá mốc mới sẵn sàng thì chọn mốc kế tiếp, không đập bù. Log ghi thời điểm chuyển gói cho tầng kết nối và khoảng cách thực đo.
- Với mồi thành công, cửa sổ tách kết thúc **4.000 ms kể từ lúc gửi lượt đập đó**, bao gồm thời gian chờ kết quả đập, mở menu và chờ xác nhận tách. Quá hạn thì **dừng chức năng và bỏ lượt đập kế tiếp**; không gửi lại gói tách chưa rõ kết quả. Phản hồi muộn vẫn được cập nhật; kiểm tra trạng thái rồi đăng nhập lại để đồng bộ trước khi chạy tiếp.
- Đây là lịch phía ứng dụng, không phải cam kết đúng tuyệt đối 5.000 ms trên socket/server: lịch JVM, hàng đợi gửi, độ trễ mạng, thời gian mở menu và tìm seed có thể làm trễ/bỏ mốc.

Tài nguyên và lưu dữ liệu:

- Bộ tìm dùng **một luồng nền chung**, hàng đợi giới hạn; mỗi account có lịch sử/khoảng tìm/trạng thái ứng viên riêng. Quét lần lượt, chỉ đếm và giữ ứng viên đầu tiên, không cấp mảng 10 triệu seed cho mỗi account. Trong lúc chờ kết quả tìm, bot không tiêu thêm đá.
- Giới hạn 512 kết quả cho một chuỗi để chặn lịch sử tăng vô hạn; tới giới hạn thì dừng. Có thể dừng auto bằng `p`; phần tìm đang chạy có thể hoàn tất khoảng hiện tại, nhưng không tự tiếp tục khoảng mới khi auto đã dừng. Đóng phiên hoặc đổi chế độ hủy tác vụ tìm.
- Nếu thiếu đá mồi, có thể luyện 3 viên đá dư; bộ đá giữ cho món chính không được dùng để luyện thêm đá mồi. Vì luyện cũng dùng RNG, tỷ lệ tính từ 3 viên và kết quả luyện được thêm vào chuỗi để tiến đúng một lượt RNG theo source; lượt luyện không được tính thay cho 15 lượt đập mồi. Các hiệu ứng/sự kiện server gọi thêm RNG vẫn nằm ngoài mô hình. Nếu không đủ tài nguyên để luyện, trả quyền cho tác vụ auto để tiếp tục kiếm tài nguyên.
- Nhật ký `GearBaitHistory` giữ tối đa 512 dòng gần nhất, có mã phiên, thời gian gửi, loại mồi/chính/luyện, ID món (hoặc ID đá đầu vào khi luyện), cấp trước, ID đá, tỷ lệ tính, thành công/thất bại, seed ứng viên và số dự đoán. Lưu qua lần mở app trong thư mục cài đặt riêng của account, dưới tên record mã hóa Base64 `R2VhckJhaXRIaXN0b3J5.bin`; nội dung UTF-8 CSV. Nhật ký cũ chỉ dùng xem lại, không dùng tiếp để đoán RNG sau reconnect. `\messages` xem tiến trình gần nhất; mở lại `dapdo` xem khoảng tìm/số ứng viên.

**Một ứng viên duy nhất trong khoảng đã xét không có nghĩa seed thật của server.** Source dùng RNG chung; server có thể đã gọi rất nhiều lần trước lượt mồi đầu tiên và tiếp tục bị xen lượt. Mô hình hiện còn giả định lượt mồi đầu là lần `nextInt(100)` đầu tiên của seed ứng viên. Chưa có bằng chứng chế độ này tăng tỷ lệ thực tế hoặc đạt 70%/95%.

## Kết quả mô phỏng trước khi tích hợp mồi

Đã thử chiến thuật **15 kết quả mồi ở tỷ lệ 25% → lấy một trạng thái RNG khớp chuỗi → xả lượt dự đoán ≥40 → đập thật ở lượt dự đoán <40**. Lấy mẫu 2 triệu trạng thái ứng viên độc lập với RNG giả lập server, giữ trạng thái đầu tiên khớp toàn bộ 15 kết quả. Mỗi kịch bản chạy 500.000 lần, giới hạn xả 20 lượt; không tìm được ứng viên hoặc hết lượt xả thì nâng bình thường. Bài thử không dùng tài khoản thật.

| Mô phỏng | Đập thường | Chọn lượt theo seed đoán | Chênh lệch, khoảng 95% theo cặp |
|---|---:|---:|---:|
| RNG riêng, không bị xen lượt | 40,089% | 40,012% | −0,077 điểm % [−0,228; +0,074] |
| RNG chung, xen ngẫu nhiên 0–5 lượt | 40,061% | 40,146% | +0,085 điểm % [−0,066; +0,236] |

Không thấy mức tăng có ý nghĩa trong bài thử này; trung bình còn tốn khoảng 1,56 lượt xả ngoài 15 lượt lấy mẫu. Đây là kiểm tra một cách chọn seed từ mẫu, không phải vét cạn toàn bộ trạng thái hay bằng chứng mọi phương pháp đều bất khả thi. Các số như 50/60/20 do seed ứng viên sinh ra chỉ là giả thuyết, không phải số server đã trả. Bài thử này khác bộ lọc tuần tự 10 triệu seed vừa tích hợp theo yêu cầu; nó không xác minh hiệu quả của bản tích hợp mới. Giả lập RNG xen lượt cũng không tái tạo toàn bộ hoạt động server; chưa tính thêm chi phí/tác động tách đá.

Chạy lại bằng Java 17+, từ thư mục `client-gui`:

```sh
java tools/RngBaitExperiment.java
```

[Mã bài thử](../tools/RngBaitExperiment.java) đối chiếu 400.000 lượt với `java.util.Random` trước khi mô phỏng. Tỷ lệ mồi 25% chỉ là ví dụ thử nghiệm; tỷ lệ thực phụ thuộc món đồ, đá và luật server, không thể gán cố định chỉ dựa vào ID đá.

## Phạm vi kiểm thử

**Bản có mồi chỉ được build và rà soát mã; không chạy test hay live test theo yêu cầu.** Kết quả 334 assertions đã báo trước đó thuộc phiên bản trước khi thêm mồi, không chứng nhận luồng tách/dự đoán/nhịp gửi hiện tại.

`sh build.sh test` chạy kiểm thử offline: bộ lọc option, ngoại lệ giữ đồ, Wanted, trang bị đang mặc ngoài Wanted, không thay đồ tốt bằng đồ 3x, giới hạn thật của trang bị, các mốc đá 5/7/8/9/10, yên dự phòng, cấu hình hai tài khoản, nâng +9 có/không có tùy chọn bình thường, gói bỏ/mặc đồ, phản hồi tháo → đập trượt → mặc lại, luyện 3 viên thành công/thất bại và phản hồi đến sau khi dừng. Các phản hồi đập/luyện chạy qua bộ giải mã PBE thật với dữ liệu giả lập. Mốc nâng cao dùng vật phẩm giả lập có cấp yêu cầu tương ứng; không có nghĩa bộ Wanted 3x thật nâng được quá +8.

Cần live test đường về làng/thợ rèn, nhận option và toàn bộ chuỗi thao tác trên server đang chơi. Thử trên một tài khoản trước; nếu kẹt, gửi `\status`, `\messages`, ID món đồ và bước mong đợi. Chưa có số đo RAM/100 tài khoản cho menu này.
