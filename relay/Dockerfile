# scrcpy-relay 이미지. 빌드 맥락은 저장소 맨 위다(규약 protocol/ 을 시험이 읽는다): docker build -f relay/Dockerfile .
# 맥락에 들어가는 것은 맨 위 .dockerignore 가 relay/·protocol/·web/·VERSION 으로 좁힌다(웹 빌드 결과는 web 단계가 다시 만든다).
#
# 소리 부호기(FLAC: xiph libFLAC, Opus: xiph libopus + hraban/opus)를 cgo 로 쓰므로 Alpine(musl)에서 빌드하고 정적으로 묶는다.
# 최종 이미지는 scratch 위에 바이너리 하나다. 아키텍처는 빌드하는 기계를 따른다(amd64·arm64).
# 이미지는 태그와 다이제스트로 고정한다.
# 웹 보기 화면(web/, TypeScript): 형 검사·시험(규약 상수·벡터) 뒤 esbuild 결과를 relay/webui/dist 로(go:embed). 크기 예산(web/build.mjs)을 넘으면 실패한다.
FROM node:26.12.0-alpine@sha256:6f08a523443ddedf52941874c203475b0ad503e859ad70cb26ab8be9a517dbd5 AS web
WORKDIR /src/web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY protocol/ /src/protocol/
COPY VERSION /src/VERSION
COPY web/ ./
# 웹 빌드 표시: <판>+<커밋>.<소스 해시>. 판은 맨 위 VERSION, 맥락에 .git 이 없어 커밋은 빌드 인자로 넘긴다(없으면 build.mjs 가 "nogit").
ARG WEB_COMMIT=
RUN mkdir -p /src/relay/webui/dist && npm run typecheck && npm test && npm run build

FROM golang:1.27.5-alpine@sha256:116c17d8c68fa18fe4d06e6701246279c4640780f2b45d91282fa33b3bc8e3b1 AS deps
# libFLAC 은 Alpine 꾸러미(flac-static, Ogg 지원이라 libogg 도 정적으로), libopus 는 Alpine 에 정적 라이브러리 꾸러미가 없어
# 소스에서 빌드한다(xiph 가 공개한 SHA256 으로 확인).
RUN apk add --no-cache gcc musl-dev pkgconf make flac-dev flac-static libogg-static
ARG OPUS_VERSION=1.6.1
ARG OPUS_SHA256=6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
RUN wget -q -O /tmp/opus.tar.gz "https://downloads.xiph.org/releases/opus/opus-${OPUS_VERSION}.tar.gz" \
 && echo "${OPUS_SHA256}  /tmp/opus.tar.gz" | sha256sum -c - \
 && tar -xzf /tmp/opus.tar.gz -C /tmp \
 && cd "/tmp/opus-${OPUS_VERSION}" \
 && ./configure --prefix=/usr/local --disable-shared --enable-static --disable-doc --disable-extra-programs >/dev/null \
 && make -j"$(nproc)" >/dev/null && make install >/dev/null \
 && cd / && rm -rf /tmp/opus*
# hraban/opus 의 .opus 파일 읽기(libopusfile)는 쓰지 않는다: nolibopusfile. 시험(-race)도 cgo 가 있어야 한다.
ENV CGO_ENABLED=1 PKG_CONFIG_PATH=/usr/local/lib/pkgconfig GOFLAGS=-tags=nolibopusfile

FROM deps AS build
WORKDIR /src/relay
COPY relay/go.mod relay/go.sum ./
RUN go mod download
COPY protocol/ /src/protocol/
COPY VERSION /src/VERSION
COPY relay/ ./
# scrcpy-server(Genymobile/scrcpy, Apache-2.0)는 저장소에 없다: 공식 GitHub 릴리스에서 받아 SHA-256 을 대조한다(어긋나면 빌드 실패).
RUN sh scripts/fetch-scrcpy-server.sh
COPY --from=web /src/relay/webui/dist/ ./webui/dist/
# 정적 링크(-extldflags -static). netgo·osusergo: 이름 풀기·사용자 찾기는 Go 것(scratch 에 libc 설정 파일이 없다).
# 동적 링크가 끼면(INTERP) 빌드를 멈춘다. 판 번호(main.version)는 맨 위 VERSION 에서.
RUN go build -trimpath -tags nolibopusfile,netgo,osusergo -ldflags="-s -w -linkmode external -extldflags -static -X main.version=$(cat /src/VERSION)" -o /out/scrcpy-relay . \
 && ! readelf -l /out/scrcpy-relay | grep -q INTERP \
 && mkdir -p /out/state

# 검사 단계: docker build --target test 일 때만 돈다(기본 빌드는 이 단계를 건너뛴다). 시험 벡터(protocol/vectors.json·audio_pieces.bin·constants.json)가 코드와 같은지도 본다.
# -race 는 Alpine(musl)에서도 돈다(Go 1.27, amd64·arm64 확인).
FROM build AS test
RUN go vet ./... && go test -count=1 -race ./...

# 최종: scratch 위에 바이너리 하나. 셸이 없어 헬스체크도 바이너리가 스스로 한다(자기 리스너만, adb 는 정보로만).
FROM scratch
COPY --from=build /out/scrcpy-relay /scrcpy-relay
# 기억할 것(화면 키보드 want)을 두는 곳. 빈 이름 붙은 볼륨을 처음 붙이면 이 폴더의 주인(65534)을 따른다.
COPY --from=build --chown=65534:65534 /out/state /state
USER 65534:65534
HEALTHCHECK --interval=60s --timeout=10s --start-period=10s --retries=3 CMD ["/scrcpy-relay", "healthcheck"]
ENTRYPOINT ["/scrcpy-relay"]
