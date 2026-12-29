FROM python:3.12-alpine
WORKDIR /app
RUN pip install --no-cache-dir paho-mqtt==2.1.0
COPY simulator.py /app/simulator.py
CMD ["python", "-u", "/app/simulator.py"]
