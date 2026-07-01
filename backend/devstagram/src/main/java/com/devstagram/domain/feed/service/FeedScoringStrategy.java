package com.devstagram.domain.feed.service;

import java.time.ZoneId;

import org.springframework.stereotype.Component;

import com.devstagram.domain.post.entity.Post;

@Component
public class FeedScoringStrategy {

    // ==============================
    // 📊 Global Score Weight
    // ==============================
    private static final double LIKE_WEIGHT = 5.0;

    // ==============================
    // 🎯 Personal Score Weight
    // ==============================
    private static final double TECH_MATCH_WEIGHT = 40.0;
    private static final double FOLLOWER_WEIGHT = 20.0;

    // ==============================
    // ⏳ Time Decay
    // ==============================
    private static final double GRAVITY = 1.5; // 글로벌 피드 감쇄 속도
    private static final double PERSONAL_GRAVITY = 0.8; // 개인 피드 감쇄 속도 (느린 감쇄)
    private static final double TIME_SMOOTHING = 2.0;

    // ==============================
    // ✅ Global Score (인기 기반)
    // ==============================
    public double calculateGlobalScore(Post post) {
        double baseScore = post.getLikeCount() * LIKE_WEIGHT;
        return applyTimeDecay(post, baseScore);
    }

    // ==============================
    // ✅ Personal Score (유저 맞춤)
    // ==============================
    public double calculatePersonalScore(Post post, boolean isFollower, float[] userTechVector) {
        double score = 0.0;

        score += TECH_MATCH_WEIGHT * cosineSimilarity(userTechVector, post.getTechVector());

        if (isFollower) {
            score += FOLLOWER_WEIGHT;
        }

        return applyTimeDecay(post, score, PERSONAL_GRAVITY);
    }

    private double cosineSimilarity(float[] a, float[] b) {
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) return 0.0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    // ==============================
    // 🔥 좋아요 증감 반영 (Global 전용)
    // ==============================
    public double getLikeDelta(Post post, boolean isIncrement) {
        double delta = LIKE_WEIGHT;
        double decayed = applyTimeDecay(post, delta);
        return isIncrement ? decayed : -decayed;
    }

    // ==============================
    // ⏳ Time Decay 공통 함수
    // ==============================
    private double applyTimeDecay(Post post, double score) {
        return applyTimeDecay(post, score, GRAVITY);
    }

    private double applyTimeDecay(Post post, double score, double gravity) {
        long postMillis =
                post.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();

        long nowMillis = System.currentTimeMillis();

        double hoursPassed = (double) (nowMillis - postMillis) / (1000.0 * 60 * 60);

        return score / Math.pow(hoursPassed + TIME_SMOOTHING, gravity);
    }
}
