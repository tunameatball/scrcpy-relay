// Package webui 는 웹 보기 화면의 정적 파일이다(web/ 의 esbuild 결과가 dist/ 에 들어간다: cd web && npm run build).
// 이미지 빌드(relay/Dockerfile)는 node 단계에서 만든 dist/ 를 넣는다. dist/ 가 비어 있으면(.gitkeep 만) 중계기는 화면 없이 뜬다.
package webui

import (
	"embed"
	"io/fs"
)

//go:embed all:dist
var dist embed.FS

// FS 는 dist/ 를 뿌리로 하는 파일 묶음(index.html, assets/…).
func FS() fs.FS {
	f, err := fs.Sub(dist, "dist")
	if err != nil {
		panic(err)
	}
	return f
}
