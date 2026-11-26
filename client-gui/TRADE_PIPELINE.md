# Thiết Kế & Triển Khai Menu 18 "Giao dịch · Chia sẻ trang bị" (`TradeRuntime`)

> [!IMPORTANT]
> Luồng Menu 18 chạy nền như Đập đồ riêng (chỉ cần bật 1 nút duy nhất), tự động lắng nghe cho/nhận trang bị 4+2 không khóa qua **Bạn bè & Thù địch đang online** (`bP.f`, `bP.i` với `aR.a` thuộc `1..3`) và tuyệt đối không chạy khi đang đi Hang động (`CaveRuntime`).

## 1. Quy trình chuẩn (Production)
1. **Người cho đồ (Sender A — vẫn giữ auto)**:
   - Tự động quét chỉ số trang bị không khóa (`opcode 42`, `bK.c(3, slot)`). Khi phát hiện trang bị `kind 0..9` không khóa, đủ **option 1 `>= 4` dòng** (`bp.b == 0 || bp.b == 1`, gồm cả dòng hệ/gốc nếu có) + **option 2 `>= 2` dòng kích ẩn** (`bp.b == 2`, không tính các dòng kích cấp độ `bp.b == 3..7`), không phải đồ mồi và bản thân không cần dùng:
   - Làm mới danh sách Bạn bè (`-30:-85`) / Thù địch (`-30:-84`) và nhắn tới toàn bộ người đang **online** (`aR.a in 1..3`, bỏ qua `0` offline và `4` lời mời chờ):
     `"bán đồ dcs id<id> quan tâm ib"`
   - Trong lúc rao và gom phản hồi, người cho **không dừng auto đánh quái**.
2. **Người nhận (Receiver B — vẫn giữ auto khi hỏi mua)**:
   - Khi nghe tin rao, kiểm tra tương thích phái/giới tính/cấp độ, còn >= 1 ô trống túi, và nhân vật **chưa có món trên người hoặc món trên người chưa đủ chỉ số (hoặc cấp thấp hơn)**:
   - Nếu cần: nhắn lại **`"i need id<id>"`** và **vẫn tiếp tục auto** (chỉ dừng nếu thắng cuộc). Nếu không cần: im lặng giữ nguyên auto.
3. **Bầu chọn ngẫu nhiên (`"xin chúc mừng"` / `"good luck"`)**:
   - Hết cửa sổ gom tin (`3.5s`), Sender A chọn **ngẫu nhiên 1 người** trong các người nhắn `i need id<id>`:
     - Nhắn cho người thắng: **`"xin chúc mừng id<id>"`**
     - Nhắn cho tất cả những người còn lại: **`"good luck"`** (những người thua không làm gì cả, tiếp tục auto).
4. **Dừng auto an toàn tại Cột khu, Hàng đợi nhiều món & Timeout 3 phút**:
   - Người thắng nhận `"xin chúc mừng id<id>"`: lưu trạng thái Tầng 2 (`savedActive`), **tạm dừng auto (`p`)**, di chuyển về cạnh **Cột khu (`NPC 13`)** và nhắn tọa độ ngắn: **`"id<id> <map>-<khu>-<x>:<y>"`**, chờ tối đa **3 phút** (`180_000ms`). Quá 3 phút tự hủy và quay lại auto.
   - Nếu A rao nhiều món và nhiều người thắng khác nhau gửi tọa độ cùng lúc: A giao dịch **lần lượt từng người** (`pendingSellerQueue`), xong lượt trước mới chuyển sang người tiếp theo rồi mới quay về `savedActive`.
   - Nếu A chạy tới mà **không thấy đối tác** tại điểm hẹn -> tự hủy phiên giao dịch và **rao lại món đồ**.
   - Nếu A **không thể sang map/khu của người mua** (kẹt `gm`/map không tới được/khu lỗi): A nhắn **`"về làng kojin 10-20 id<id>"`**, cả A và người mua cùng về **Làng Kojin (Map 10 Khu 20)** cạnh Cột khu để giao dịch rồi tự quay lại map farm.
5. **Giao dịch chuẩn client & Tầng loại trừ**:
   - Mời giao dịch (`bK.s(cid)` / opcode `43`) -> Chấp nhận (`bK.l` / opcode `44`) -> Mở UI (`37`) -> Người nhận khóa trước (`0` món, opcode `45`) -> Người cho đặt món đồ vào khay `bP.B[0]` & Khóa (`bK.a(0, tray)` / opcode `45`) -> Chờ đủ **5 giây** -> Đồng ý (`bK.i()` / opcode `46`) -> Hoàn tất (`58`) -> Quay về `savedActive`.
   - Tuyệt đối không thực hiện khi đang ở trong **Hang động** (`CaveRuntime.isRunning()` hoặc `CaveRuntime.isCaveMapId`), đang đối thoại NPC NVHN, PK âm hoặc đang xử lý ở Kojin.

---

## 2. Sơ đồ luồng hoạt động

```mermaid
sequenceDiagram
    participant S as Sender A (Đồ dư 4+2)
    participant O as Bạn bè/Thù địch ONLINE
    participant W as Người thắng (Ngẫu nhiên 1 người)
    participant L as Người thua (Còn lại)

    Note over S: Chạy nền (trừ Hang động / PK âm / Kojin)
    S->>O: "bán đồ dcs id158 quan tâm ib" (vẫn auto)
    W-->>S: "i need id158" (vẫn auto)
    L-->>S: "i need id158" (vẫn auto)
    S->>S: Chọn ngẫu nhiên 1 người thắng
    S->>W: "xin chúc mừng id158"
    S->>L: "good luck" (tiếp tục auto)
    W->>W: Dừng auto -> Chạy về Cột khu (NPC 13), chờ <= 3 phút
    W-->>S: "id158 37-18-240:360"
    alt Nhiều người thắng nhiều món khác nhau
        S->>S: Đưa vào hàng đợi, giao dịch lần lượt từng người
    end
    alt Không sang được Map/Khu của W
        S->>W: "về làng kojin 10-20 id158"
        S->>W: Cả 2 cùng về Map 10 Khu 20 Cột khu
    end
    S->>W: Mời giao dịch (43) -> W nhận (44) -> W khóa trước -> S đặt đồ & khóa -> Chờ 5s -> Đồng ý (46/58)
    Note over S,W: Nếu không thấy đối tác -> S hủy & rao lại món đồ; xong hàng đợi -> quay lại savedActive
```

---

## 3. Bảng ánh xạ Opcode & Hàm Client (`headless.jar`)

| Thao tác | Chiều | Opcode | Hàm trong Client (`bK` / `bH` / `bP`) |
|---|---|---|---|
| Quét chỉ số vật phẩm | Client -> Server | `42` | `bK.a().c(3, slot)` |
| Cập nhật Bạn bè / Thù địch | Client -> Server | `-30` (`-85`, `-84`) | `bK.a().t()`, `bK.a().u()` |
| Gửi / Nhận PM | Hai chiều | `-22` | `bK.a().a(toName, msg)` / `bH.a` |
| Mời giao dịch | Client -> Server | `43` | `bK.a().s(int targetCharId)` |
| Nhận lời mời giao dịch | Server -> Client | `43` | `bH.a(by)`: `readInt(inviterCharId)` |
| Chấp nhận mời giao dịch | Client -> Server | `44` | `bK.a().l(int inviterCharId)` |
| Mở giao diện giao dịch | Server -> Client | `37` | `bP.a().r()`, `bP.h = true` |
| Khóa giao dịch | Hai chiều | `45` | `bK.a().a(0, bP.B)` / `bP.x = 1` |
| Đồng ý giao dịch (sau 5s) | Hai chiều | `46` | `bK.a().i()` |
| Đóng / Hủy giao dịch | Hai chiều | `57` | `bK.a().h()` / `bP.a().s()` |
| Hoàn tất giao dịch | Server -> Client | `58` | `bP.B = null`, `bP.C = null`, `bP.a().s()` |

---

## 4. Các file mã nguồn triển khai
- [TradeRuntime.java](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/main/java/pbe/legacy/TradeRuntime.java)
- [Bridge.java](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/main/java/pbe/legacy/Bridge.java)
- [LegacyEngine.java](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/main/java/pbe/legacy/LegacyEngine.java)
- [GearTests.java](file:///Users/zonnest/Google Studio AI/untitled folder 2/pbe-client-gui/client-gui/src/test/java/pbe/legacy/GearTests.java)
