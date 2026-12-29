import json
import os
import random
import signal
import sys
import threading
import time
from datetime import datetime, timezone

import paho.mqtt.client as mqtt

BROKER_HOST = os.getenv("MQTT_HOST", "mosquitto")
BROKER_PORT = int(os.getenv("MQTT_PORT", "1883"))
MQTT_USER = os.getenv("MQTT_USERNAME", "")
MQTT_PASS = os.getenv("MQTT_PASSWORD", "")
INTERVAL_SEC = float(os.getenv("PUBLISH_INTERVAL_SEC", "5.0"))

NODES = [
    {"deviceId": "gw-stm32-rs485-01", "protocol": "MODBUS_RTU", "baseTemp": 25.4, "baseHum": 52.0, "baseHeap": 128},
    {"deviceId": "node-esp32-env-02", "protocol": "MQTT", "baseTemp": 24.1, "baseHum": 49.5, "baseHeap": 168},
    {"deviceId": "gw-coap-bridge-03", "protocol": "COAP", "baseTemp": 26.2, "baseHum": 55.3, "baseHeap": 96},
]

active_faults: dict[str, str] = {}
fault_lock = threading.Lock()
stop_event = threading.Event()


def build_telemetry(node: dict) -> dict:
    device_id = node["deviceId"]
    with fault_lock:
        fault = active_faults.pop(device_id, None)

    payload = {
        "deviceId": device_id,
        "protocol": node["protocol"],
        "temperatureC": round(node["baseTemp"] + random.uniform(-1.0, 1.8), 1),
        "humidityPct": round(node["baseHum"] + random.uniform(-3.0, 4.0), 1),
        "rssiDbm": random.randint(-72, -54),
        "freeHeapKb": max(64, node["baseHeap"] + random.randint(-6, 6)),
        "crcErrorRate": 0.0,
        "packetLossPct": round(random.uniform(0.0, 1.5), 1),
        "reconnectCount": 0,
        "recordedAt": datetime.now(timezone.utc).isoformat(),
    }

    if node["protocol"] == "MODBUS_RTU":
        payload["rawFrameHex"] = "01 03 00 00 00 02 C4 0B"
    elif node["protocol"] == "COAP":
        payload["rawFrameHex"] = "40 01 12 34 B3 65 6E 76"

    if fault == "RS485_CRC":
        payload["crcErrorRate"] = 0.28
        payload["rawFrameHex"] = "01 03 04 00 FA 02 10 FF EE"
    elif fault == "ESP32_RECONNECT_STORM":
        payload["reconnectCount"] = 9
        payload["freeHeapKb"] = 19
        payload["rssiDbm"] = -89
    elif fault == "COAP_PACKET_LOSS":
        payload["packetLossPct"] = 36.4
        payload["rawFrameHex"] = "40 01 1A 2B B3 65 6E 76 FF 7B 22 74 22 3A 32 36 7D"
    elif fault == "SENSOR_ANOMALY":
        payload["temperatureC"] = 98.4
        payload["humidityPct"] = 2.1
        payload["rawFrameHex"] = "01 04 04 03 D8 00 15 00 00"

    return payload


def on_connect(client: mqtt.Client, _userdata, _flags, reason_code, _properties):
    print(f"[iot-simulator] connected reason={reason_code}", flush=True)
    client.subscribe("iot/+/cmd", qos=1)


def on_message(_client: mqtt.Client, _userdata, msg: mqtt.MQTTMessage):
    parts = msg.topic.split("/")
    if len(parts) < 3:
        return
    device_id = parts[1]
    try:
        data = json.loads(msg.payload.decode("utf-8"))
        if data.get("action") == "inject_fault" and data.get("faultType"):
            with fault_lock:
                active_faults[device_id] = str(data["faultType"]).upper()
            print(f"[iot-simulator] queued fault {data['faultType']} for {device_id}", flush=True)
    except Exception as exc:
        print(f"[iot-simulator] invalid cmd payload: {exc}", flush=True)


def main() -> int:
    signal.signal(signal.SIGTERM, lambda *_: stop_event.set())
    signal.signal(signal.SIGINT, lambda *_: stop_event.set())

    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id="hivelumi-edge-simulator")
    if MQTT_USER:
        client.username_pw_set(MQTT_USER, MQTT_PASS)
    client.on_connect = on_connect
    client.on_message = on_message
    client.reconnect_delay_set(min_delay=2, max_delay=30)

    while not stop_event.is_set():
        try:
            client.connect(BROKER_HOST, BROKER_PORT, keepalive=60)
            client.loop_start()
            break
        except Exception as exc:
            print(f"[iot-simulator] waiting for broker {BROKER_HOST}:{BROKER_PORT}: {exc}", flush=True)
            stop_event.wait(3.0)

    while not stop_event.is_set():
        for node in NODES:
            topic = f"iot/{node['deviceId']}/telemetry"
            payload = build_telemetry(node)
            client.publish(topic, json.dumps(payload, ensure_ascii=False), qos=1)
        stop_event.wait(INTERVAL_SEC)

    client.loop_stop()
    client.disconnect()
    return 0


if __name__ == "__main__":
    sys.exit(main())
