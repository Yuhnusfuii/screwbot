# Screw Bot

Bot Android tự chơi game gỡ ốc vít: nhìn màn hình, tính nước đi, rồi tự chạm. / Android bot that plays a screw puzzle by itself.

## Cài đặt

1. Tải `screwbot-x.y.z.apk` ở [Releases](https://github.com/Yuhnusfuii/screwbot/releases/latest) và cài (Android 11 trở lên).
2. Mở app, cấp quyền **Hiển thị trên ứng dụng khác** và bật **Dịch vụ trợ năng** "Screw Bot".
   Nếu Android báo "Cài đặt bị hạn chế": Cài đặt → Ứng dụng → Screw Bot → ⋮ → Cho phép cài đặt bị hạn chế.
3. Bấm **Bật bot nổi**, mở game, vào level rồi bấm **▶ Auto**.

## Bảng nổi

| Nút | Việc |
|---|---|
| ▶ Auto | Chơi hết level, rồi chờ level sau |
| ⏭ 1 | Đi một nước |
| ⏹ | Dừng |
| 🐞 | Vẽ những gì bot nhìn thấy (chậm hơn một chút) |
| 📷 | Lưu ảnh màn hình và nhật ký để báo lỗi |

Đừng để bảng nổi che bàn chơi: bot sẽ phải ẩn nó mỗi lần chụp, chậm hơn.

## Bot tự học / Learning

Bot nhớ từng màn: nước nào dẫn tới thắng, nước nào dẫn tới bí. Khi bí, cứ để bot chạy và bấm **chơi lại màn**: bot tự
nhận ra ván mới và thử cách khác. Khi đã thắng một màn, lần sau nó đi theo đúng cách đó (🧠).
Khi thua, bot còn **tự tập** (🎓): dựng lại màn vừa chơi thành mô phỏng và chơi thử tới 1 phút để tìm cách thắng, rồi mới
cần bạn bấm chơi lại. Trí nhớ được giữ khi cập nhật app; xoá ở thẻ **Kinh nghiệm**.

The bot remembers for every level which moves led to a win or a dead end. When it is stuck, leave it running and restart
the level: it goes on by itself and tries another way. A way that has won is repeated.
After a lost game it also practises (🎓): it rebuilds the level as a simulation and plays that for up to a minute.

## Cập nhật

App tự kiểm tra bản mới mỗi khi mở. Bấm **Tải & Cài đặt** là xong.
