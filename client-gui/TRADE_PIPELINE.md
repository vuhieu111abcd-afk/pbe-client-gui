# Thiết Kế & Triển Khai Chi Tiết Menu "Giao dịch · Chia sẻ trang bị" (`TradeRuntime`)

## 1. Mục tiêu tính năng
Tự động hóa hoàn toàn quy trình **chia sẻ trang bị dư (đủ 4 dòng thường + 2 dòng kích ẩn, không khóa)** giữa các nhân vật đang treo auto trong cùng map/khu up mà không cần thao tác tay:
1. **Người nhặt được đồ dư (Sender)**:
   - Khi nhặt được trang bị (`kind 0..9`) **không khóa** (`!aS.a`), đã quét chỉ số (`opcode 42`) đạt **đủ 4 dòng thường (`category 0 >= 4`) + 2 dòng kích ẩn (`category 2 >= 2`)**, nhưng **bản thân không cần dùng** (khác giới tính, vũ khí khác phái/hệ, hoặc trên người đã mặc món cùng loại có chỉ số đủ và cấp độ `>=` món nhặt được).
   - Tự động nhắn tin riêng (`opcode -22` — `bK.a(toName, msg)`) cho **tất cả người chơi đang có mặt trong khu up** (`bP.j` / `vCharInMap`).
   - Nếu món đồ vẫn chưa có ai nhận mà **có người chơi mới bước vào khu**, tự động nhắn tin ngay cho người mới vào.
   - Nội dung tin nhắn tự nhiên: `"Mình có <Tên trang bị> (<ID>)"` (không kèm câu hướng dẫn `"chat lại ... để giao dịch"`).
2. **Người nhận tin nhắn (Receiver)**:
   - Nhân vật đã bật chức năng **Giao dịch** khi nhận tin nhắn riêng sẽ tự động kiểm tra trang bị đang mặc (`aL.c`) và túi đồ (`aL.a`):
     - Nếu món đồ phù hợp với **giới tính**, **môn phái/hệ**, **cấp độ nhân vật**, túi còn chỗ trống (`free >= 1`), và nhân vật **đang thiếu món đó** (chưa mặc, đang mặc đồ thiếu dòng, hoặc đang mặc đồ cấp thấp hơn): tự động trả lời tin nhắn riêng là **`accept`**.
     - Ngược lại (không mặc được hoặc đã có món tương đương/tốt hơn): tự động trả lời **`reject`**.
3. **Xét độ ưu tiên khi có nhiều người `accept`**:
   - **Ưu tiên 1 — Cùng nhóm (`bP.d` / `vParty`)**: Nếu có nhiều thành viên trong nhóm cùng `accept`, chọn **ngẫu nhiên 1 người** (`ThreadLocalRandom`).
   - **Ưu tiên 2 — Bạn bè (`bP.f`, `bP.h`) hoặc Thù địch (`bP.i`)**: Nếu không có ai cùng nhóm `accept`, ưu tiên người trong danh sách bạn bè hoặc thù địch (ngẫu nhiên nếu có nhiều người).
   - **Ưu tiên 3 — Người chơi khác trong khu**: Các nhân vật còn lại ngoài danh sách nhóm, bạn bè, thù địch.
4. **Hẹn gặp tại vị trí an toàn (`Cột khu`) & Tắt Auto tạm thời**:
   - Khi chọn được người nhận, **Sender** lưu lại trạng thái auto hiện tại (`map`, `zone`, lệnh `ts`/`tsx`/`auto50`), **tắt auto tạm thời** (`p`), di chuyển ra vị trí an toàn cạnh **Cột khu** (NPC template ID `13` trong `bP.n`) và gửi tin nhắn riêng báo tọa độ: `"Toạ độ giao dịch: Map <map> Khu <zone> (<x>,<y>)"`.
   - **Receiver** nhận được tin nhắn tọa độ từ Sender đã `accept`, lưu lại trạng thái auto hiện tại, **tắt auto tạm thời** (`p`), và chạy tới đúng tọa độ `<x, y>` cạnh Cột khu.
5. **Thao tác Giao dịch chuẩn Client & Bật lại Auto**:
   - **Bước 1**: Sender chọn nhân vật Receiver (`aL.a = target`) và bấm **Mời giao dịch** (`bK.j(charId)` — `opcode -30`, sub `-105`).
   - **Bước 2**: Receiver tự động **Chấp nhận lời mời giao dịch** (`bK.l(senderCharId)` — `opcode 44`), mở giao diện giao dịch (`opcode 37`, `bP.h = true`).
   - **Bước 3**: Sender đưa món đồ không khóa vào khay giao dịch (`bP.B[0] = item`, `item.c = bagSlot`) và bấm **Khóa giao dịch** (`bK.a(0, bP.B)` — `opcode 45`). Receiver cũng bấm **Khóa giao dịch** với khay trống (`bK.a(0, empty)` — `opcode 45`).
   - **Bước 4**: Khi cả 2 bên đã khóa giao dịch (`opcode 45` phản hồi `bP.w == 1 && bP.x == 1`), **chờ đủ 5 giây** (`>= 5000ms` theo bộ đếm chống lừa đảo của server NSO), sau đó cả 2 cùng bấm **Đồng ý** (`bK.i()` — `opcode 46`).
   - **Bước 5**: Khi server xác nhận hoàn tất giao dịch (`opcode 58`) hoặc hủy (`opcode 57`), **cả 2 nhân vật tự động bật lại auto ở đúng `map` và `khu` đã bật trước đó**; Receiver tự động mặc trang bị vừa nhận thông qua `GearRuntime`.

---

## 2. Sơ đồ luồng hoạt động (Sequence Diagram)

```mermaid
sequenceDiagram
    participant S as Sender (Nhặt đồ dư 4+2)
    participant Z as Người chơi trong khu (vCharInMap)
    participant R as Receiver (Đang thiếu món đó)

    S->>S: Nhặt trang bị không khóa -> Quét opcode 42 (Đủ 4 thường + 2 kích ẩn)
    S->>S: Kiểm tra bản thân không cần dùng (!needsItem)
    S->>Z: Nhắn tin riêng (opcode -22): "Mình có <Tên món> (<ID>)"
    Note over S,Z: Nếu có người mới vào khu khi đồ chưa ai nhận -> Nhắn luôn cho người mới
    Z-->>S: "reject" (Không cần / Khác hệ / Đã có)
    R-->>S: "accept" (Đang thiếu món này)
    S->>S: Gom phản hồi & Xét ưu tiên:<br/>1. Cùng nhóm (random)<br/>2. Bạn bè / Thù địch<br/>3. Người khác
    S->>S: Lưu Map.Khu & Tắt Auto ("p") -> Chạy ra Cột khu (NPC 13)
    S->>R: Nhắn tọa độ (opcode -22): "Toạ độ giao dịch: Map M Khu Z (X,Y)"
    R->>R: Lưu Map.Khu & Tắt Auto ("p") -> Chạy tới (X,Y) cạnh Cột khu
    S->>R: Chọn nhân vật & Mời giao dịch (bK.j(charId) / -30:-105)
    R->>S: Đồng ý mở giao dịch (bK.l(senderId) / opcode 44)
    Note over S,R: Server mở UI Giao dịch (opcode 37)
    S->>R: Đặt món đồ không khóa vào bP.B[0] & Bấm Khóa (bK.a(0, tray) / opcode 45)
    R->>S: Bấm Khóa giao dịch (bK.a(0, empty) / opcode 45)
    Note over S,R: Cả 2 đã khóa (w=1, x=1) -> Chờ đủ 5 giây (5000ms+)
    S->>R: Bấm Đồng ý (bK.i() / opcode 46)
    R->>S: Bấm Đồng ý (bK.i() / opcode 46)
    Note over S,R: Giao dịch hoàn tất (opcode 58)
    S->>S: Bật lại Auto ở đúng Map.Khu đã lưu
    R->>R: Bật lại Auto ở đúng Map.Khu đã lưu & Tự mặc đồ mới
```

---

## 3. Bảng ánh xạ Opcode & Hàm Client (`headless.jar`)

| Thao tác | Chiều | Opcode | Hàm trong Client (`bK` / `bH` / `bP`) |
|---|---|---|---|
| Gửi tin nhắn riêng (PM) | Client -> Server | `-22` | `bK.a().a(String toName, String text)` |
| Nhận tin nhắn riêng (PM) | Server -> Client | `-22` | `bH.a(by)`: `readUTF(sender)`, `readUTF(msg)` |
| Mời giao dịch (`tradeInvite`) | Client -> Server | `-30` (sub `-105`) | `bK.a().j(int targetCharId)` |
| Nhận lời mời giao dịch | Server -> Client | `43` | `bH.a(by)`: `readInt(inviterCharId)` |
| Chấp nhận lời mời giao dịch | Client -> Server | `44` | `bK.a().l(int inviterCharId)` |
| Mở giao diện giao dịch | Server -> Client | `37` | `bH.a(by)`: `readUTF(partnerName)`, gọi `bP.a().r()`, bật `bP.h = true` |
| Khóa giao dịch (`tradeItemLock`) | Client -> Server | `45` | `bK.a().a(int coin, aS[] items)` (ghi `item.c` là bag slot), đặt `bP.w = 1` |
| Đối phương khóa giao dịch | Server -> Client | `45` | `bH.a(by)`: đặt `bP.x = 1`, đọc `bP.z` xu và mảng `bP.C` |
| Đồng ý giao dịch (`tradeAccept`) | Client -> Server | `46` | `bK.a().i()`, đặt `bP.w = 2` (sau khi chờ `>= 5000ms` kể từ lúc `w=1, x=1`) |
| Đối phương đồng ý giao dịch | Server -> Client | `46` | `bH.a(by)`: đặt `bP.x = 2` |
| Hủy / Đóng giao dịch | Client -> Server | `56` | `bK.a().g()` |
| Giao dịch bị hủy / đóng UI | Server -> Client | `57` | `bH.a(by)`: gọi `bP.a().s()` (hoàn trả `bP.B` về túi đồ `aL.a`) |
| Giao dịch thành công | Server -> Client | `58` | `bH.a(by)`: xóa `bP.B = null`, `bP.C = null`, gọi `bP.a().s()` |

---

## 4. Cấu trúc dữ liệu kiểm tra Nhóm, Bạn bè, Thù địch & Cột khu

1. **Danh sách nhân vật trong khu (`vCharInMap`)**:
   - Trường tĩnh `bP.j` (`cv extends Vector`), chứa các phần tử kiểu `aL`.
   - Tên nhân vật: `aL.a` (`String`), ID nhân vật: `aL.h` (`int`), tọa độ: `aL.a` (`int cx`), `aL.b` (`int cy`).
2. **Danh sách thành viên Cùng nhóm (Ưu tiên 1)**:
   - Trường tĩnh `bP.d` (`cv extends Vector`), chứa các phần tử kiểu `bf`.
   - Tên thành viên nhóm: `bf.a` (`String`), ID: `bf.a` (`int`).
3. **Danh sách Bạn bè & Thù địch (Ưu tiên 2)**:
   - Bạn bè: Trường tĩnh `bP.f` và `bP.h` (`cv`), chứa các phần tử kiểu `aR` (`aR.a` là `String` tên nhân vật), cùng danh sách ưu tiên `K.a(String name)`.
   - Thù địch: Trường tĩnh `bP.i` (`cv`), chứa các phần tử kiểu `aR` (`aR.a` là `String` tên nhân vật).
4. **Vị trí an toàn cạnh Cột khu (`NPC 13`)**:
   - Tra cứu NPC Cột khu qua `bP.b(13)` (hoặc duyệt `bP.n` tìm `cE` có `cE.a.a == 13`).
   - Lấy tọa độ `(cE.a, cE.b)` làm điểm hẹn an toàn trong map/khu hiện tại.

---

## 5. Các file mã nguồn triển khai
- [`TradeRuntime.java`](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/main/java/pbe/legacy/TradeRuntime.java): Toàn bộ state machine giao dịch, quét đồ dư 4+2 không khóa, gửi/nhận PM tự động, xét ưu tiên 3 tầng, di chuyển ra Cột khu, khóa/chờ 5s/đồng ý và bật lại auto.
- [`LegacyEngine.java`](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/main/java/pbe/legacy/LegacyEngine.java): Tích hợp Menu `"Giao dịch · Chia sẻ trang bị"`, lệnh nhanh `giaodich` / `gd`, lưu trữ cài đặt `"TradeSettings"` và hook gói tin nhận/gửi.
- [`GearRuntime.java`](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/main/java/pbe/legacy/GearRuntime.java): Phối hợp kiểm tra chỉ số `hasSufficientOptions`, bảo vệ trang bị đang giao dịch và tự động mặc đồ ngay sau khi nhận.
- [`GearTests.java`](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/test/java/pbe/legacy/GearTests.java): Bộ test kiểm thử tự động toàn diện cho toàn bộ luồng Giao dịch.
