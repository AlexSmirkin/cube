#!/usr/bin/env python3
"""
Эмулятор Куба для проверки способа 3 на домашнем стенде.

Зачем: у разработчика нет ни Куба, ни объектового роутера, а проверять надо всё —
подключение к сети, обнаружение устройства, чтение серийника и дат поверки, чужие Кубы,
просроченную поверку и недоступный Куб.

Как это работает: ноутбук подключается к тому же Wi-Fi, что и телефон, и ведёт себя как Куб —
периодически рассылает UDP-анонс со своим адресом и портом и отдаёт HTTP API.
Получается ровно та же топология, что на объекте: роутер в центре, телефон и «Куб» — два
равноправных клиента.

Запуск:
    python fake_cube.py                        # один Куб
    python fake_cube.py --serial CUBE-849201   # серийник из списка метролога
    python fake_cube.py --serial ALIEN-999     # «чужой» Куб
    python fake_cube.py --expired              # просроченная поверка
    python fake_cube.py --http-port 8081 --no-broadcast   # второй Куб рядом

ВАЖНО (Windows): при первом запуске брандмауэр спросит разрешение — нужно разрешить доступ
к ЧАСТНЫМ сетям. Если профиль сети «Общественная», правило не сработает: переключите профиль
на «Частная», иначе входящие HTTP-запросы с телефона будут блокироваться.
"""

import argparse
import json
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DISCOVERY_PORT = 45678


# ---------------------------------------------------------------------------------------------
# Сеть
# ---------------------------------------------------------------------------------------------

def local_ipv4_addresses():
    """
    Все локальные IPv4-адреса машины, кроме петли.

    Наивный способ (connect к 8.8.8.8) возвращает адрес интерфейса по умолчанию — и ошибается,
    если поднят VPN, Hyper-V, VirtualBox или WSL. Тогда анонс уходит «не в тот» интерфейс,
    и телефон ничего не слышит. Поэтому рассылаем по каждому адресу отдельно.
    """
    addresses = set()
    try:
        # Основной маршрут — самый вероятный кандидат.
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.connect(("8.8.8.8", 80))
            addresses.add(probe.getsockname()[0])
        finally:
            probe.close()
    except OSError:
        pass

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            address = info[4][0]
            if not address.startswith("127."):
                addresses.add(address)
    except OSError:
        pass

    return sorted(addresses)


def broadcast_targets(local_ip: str) -> list:
    """
    Адреса для рассылки: широковещательный адрес своей подсети (надёжнее всего) плюс
    255.255.255.255 как запасной вариант.
    """
    targets = ["255.255.255.255"]
    parts = local_ip.split(".")
    if len(parts) == 4:
        # Предполагаем маску /24 — так устроено подавляющее большинство домашних сетей.
        targets.insert(0, ".".join(parts[:3] + ["255"]))
    return targets


def udp_broadcaster(serial: str, http_port: int, stop_event: threading.Event, interval: float):
    """Периодическая рассылка анонса — эмуляция «Куб сообщает о себе в локальной сети»."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)

    addresses = local_ipv4_addresses() or ["127.0.0.1"]
    print(f"[UDP] локальные адреса: {', '.join(addresses)}")

    while not stop_event.is_set():
        for address in addresses:
            payload = json.dumps({
                "device": "CUBE",
                "serial": serial,
                "ip": address,
                "port": http_port,
            }).encode("utf-8")
            for target in broadcast_targets(address):
                try:
                    sock.sendto(payload, (target, DISCOVERY_PORT))
                except OSError as error:
                    print(f"[UDP] не удалось отправить на {target}: {error}", file=sys.stderr)
        stop_event.wait(interval)
    sock.close()


# ---------------------------------------------------------------------------------------------
# HTTP API
# ---------------------------------------------------------------------------------------------

class CubeHandler(BaseHTTPRequestHandler):
    serial = "CUBE-849201"
    firmware = "2.4.1"
    last_calibration = "2025-11-01"
    next_calibration = "2026-11-01"

    def _payload(self) -> dict:
        return {
            "serial_number": self.serial,
            "firmware_version": self.firmware,
            "calibration_date": self.last_calibration,
            "next_calibration_date": self.next_calibration,
        }

    def do_GET(self):  # noqa: N802 — имя задано базовым классом
        path = self.path.split("?")[0]
        if path in ("/api/info", "/api/v1/info", "/info", "/status"):
            body = json.dumps(self._payload(), ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            print(f"[HTTP] {self.client_address[0]} -> {path} 200")
        else:
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            print(f"[HTTP] {self.client_address[0]} -> {path} 404")

    def log_message(self, fmt, *args):
        # Свой формат логирования: стандартный шумный и без пути.
        pass


# ---------------------------------------------------------------------------------------------

def main():
    parser = argparse.ArgumentParser(description="Эмулятор Куба для проверки способа 3")
    parser.add_argument("--serial", default="CUBE-849201",
                        help="серийный номер Куба. Чтобы проверить «чужой Куб», укажите серийник "
                             "не из списка метролога, например ALIEN-999")
    parser.add_argument("--http-port", type=int, default=8080, help="порт HTTP API (по умолчанию 8080)")
    parser.add_argument("--firmware", default="2.4.1", help="версия ПО в ответе API")
    parser.add_argument("--last-calibration", default="2025-11-01", help="дата последней поверки")
    parser.add_argument("--next-calibration", default="2026-11-01", help="дата следующей поверки")
    parser.add_argument("--expired", action="store_true",
                        help="сокращение: сделать поверку просроченной")
    parser.add_argument("--interval", type=float, default=2.0, help="период анонса, сек")
    parser.add_argument("--no-broadcast", action="store_true",
                        help="не рассылать анонсы (проверка состояния «сеть есть, Куба нет»)")
    args = parser.parse_args()

    next_calibration = "2020-01-01" if args.expired else args.next_calibration

    CubeHandler.serial = args.serial
    CubeHandler.firmware = args.firmware
    CubeHandler.last_calibration = args.last_calibration
    CubeHandler.next_calibration = next_calibration

    stop_event = threading.Event()
    if not args.no_broadcast:
        threading.Thread(
            target=udp_broadcaster,
            args=(args.serial, args.http_port, stop_event, args.interval),
            daemon=True,
        ).start()
    else:
        print("[UDP] рассылка анонсов отключена: приложение должно показать, "
              "что сеть есть, а Куб не отвечает")

    print(f"[HTTP] API Куба «{args.serial}» на порту {args.http_port}")
    print(f"[HTTP] поверка до {next_calibration}")
    print("[HTTP] Ctrl+C — остановить")

    server = ThreadingHTTPServer(("0.0.0.0", args.http_port), CubeHandler)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[HTTP] остановлено")
    finally:
        stop_event.set()
        server.server_close()


if __name__ == "__main__":
    main()
