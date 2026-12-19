FROM python:3.13-alpine
RUN apk add --no-cache libqrencode-tools && adduser -D -u 1000 relay && mkdir /data && chown relay /data
COPY relay.py manage.py /app/
USER relay
WORKDIR /data
ENTRYPOINT ["python3", "-u"]
CMD ["/app/relay.py", "/data/config.json"]
