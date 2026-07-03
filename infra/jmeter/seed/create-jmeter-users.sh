#!/bin/bash
# ─────────────────────────────────────────────────────────
# JMeter 동시성 테스트용 시드 유저 생성 스크립트
#
# 실행 전 조건:
#   - 서버가 실행 중이어야 함
#
# 사용법:
#   ./seed/create-jmeter-users.sh [BASE_URL] [계정 수]
#   ./seed/create-jmeter-users.sh http://localhost:8080 300
# ─────────────────────────────────────────────────────────

BASE_URL=${1:-"http://localhost:8080"}
COUNT=${2:-300}
COMMON_PW="Test1234Pw"

echo "🌱 JMeter 테스트 유저 생성 시작 (대상: ${BASE_URL}, ${COUNT}명)"
echo ""

for i in $(seq -w 1 "${COUNT}"); do
    EMAIL="jmtest${i}@devstagram.com"
    NICKNAME="jmdev${i}"

    RESPONSE=$(curl -s -o /dev/null -w "%{http_code}" \
        -X POST "${BASE_URL}/api/auth/signup" \
        -H "Content-Type: application/json" \
        -d "{
            \"email\": \"${EMAIL}\",
            \"nickname\": \"${NICKNAME}\",
            \"password\": \"${COMMON_PW}\",
            \"birthDate\": \"2000-01-01\",
            \"gender\": \"MALE\",
            \"resume\": \"JUNIOR\"
        }")

    if [[ "${RESPONSE}" == "200" || "${RESPONSE}" == "201" ]]; then
        echo "  ✅ 생성됨: ${EMAIL}"
    elif [[ "${RESPONSE}" == "409" ]]; then
        echo "  ⚠️  이미 존재: ${EMAIL}"
    else
        echo "  ❌ 실패 (${RESPONSE}): ${EMAIL}"
    fi
done

echo ""
echo "✅ 시드 유저 생성 완료"
echo "   이메일: jmtest001@devstagram.com ~ jmtest$(printf '%03d' "${COUNT}")@devstagram.com"
echo "   비밀번호: ${COMMON_PW}"
