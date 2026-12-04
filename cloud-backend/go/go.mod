module cyime-cloud-fg

go 1.22

require (
	huaweicloud.com/go-runtime v0.0.0-00010101000000-000000000000
)

// 将华为云官方下载的 functiongraph-go-runtime-sdk-1.0.1.zip 解压到 ./go-runtime
replace huaweicloud.com/go-runtime => ./go-runtime
