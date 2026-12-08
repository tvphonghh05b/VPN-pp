# VN-JP Bypass VPN (v2.0) — Android Anti-DPI VPN

Ứng dụng VPN mã nguồn mở cho Android tích hợp lõi **Xray-core (`libv2ray.aar`)** và **hev-socks5-tunnel**, tối ưu cho khả năng vượt tường lửa DPI gắt và lọc máy chủ **Việt Nam (VN)** / **Nhật Bản (JP)**.

## Tính năng chính (v2.0)
- **Đa giao thức vượt tường lửa:** Hỗ trợ `VLESS + REALITY`, `XHTTP (SplitHTTP)`, `Trojan`, `VMess`, `Shadowsocks` trên TCP / WS / gRPC / HTTPUpgrade / XHTTP.
- **Chống kiểm duyệt sâu (Anti-DPI):** Tích hợp **TLS Fragmentation** (chế độ tiêu chuẩn `10-20 byte` và chế độ siêu gắt `1-5 byte`) + tùy chỉnh **SNI giả mạo** trực tiếp trên giao diện.
- **Kiểm tra tốc độ thực (Real Xray Delay):** Tự động kiểm tra kết nối thực tế xuyên qua lõi Xray (`measureOutboundDelay`) thay vì chỉ đo ping cổng TCP.
- **Chống rò rỉ DNS & IPv6:** Bọc toàn bộ lưu lượng IPv4 + IPv6 qua TUN với `mapdns` phân giải tên miền từ xa, đồng thời tinh chỉnh giới hạn phiên và UDP timeout (`60s`) để tránh lỗi treo kết nối khi chạy lâu.
- **Lưu cấu hình & Theo dõi tốc độ trực tiếp:** Tự lưu link node hoặc URL Subscription riêng, hiển thị tốc độ Upload/Download trực tiếp và có nút ngắt VPN ngay trên thanh thông báo.

## Cách tạo file APK bằng GitHub Actions (Không cần Android Studio)
1. **Giải nén** file `.zip` này ra một thư mục trên máy tính hoặc điện thoại.
2. Tạo một Repository mới trên GitHub → chọn **Upload files** → tải toàn bộ các tệp và thư mục bên trong lên (đảm bảo có thư mục `.github/workflows/build-apk.yml`).
3. Vào tab **Actions** → chọn **Build VN-JP Bypass VPN APK** → nhấn **Run workflow** (hoặc chờ tự chạy sau khi upload).
4. Sau 2–4 phút, mở lần chạy có dấu tích xanh → kéo xuống **Artifacts** → tải **`VN-JP-BypassVPN-v2.0-APK`** → giải nén và cài file **`VN-JP-BypassVPN-v2.0.apk`** lên điện thoại Android (Android 10 trở lên).
