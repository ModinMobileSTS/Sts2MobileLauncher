// Host-only allocation control-flow fixture. The runner inserts the real C++
// patch block; pool helpers are stubs, NOT tests of Godot containers or reset.
#include <cstdint>
#include <iostream>
#include <map>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>

using VkDescriptorPool = uint64_t;
using VkDescriptorSet = uint64_t;
using VkResult = int32_t;
constexpr uint64_t VK_NULL_HANDLE = 0;
constexpr VkResult VK_SUCCESS = 0;
constexpr VkResult VK_ERROR_FRAGMENTED_POOL = -12;
constexpr VkResult VK_ERROR_OUT_OF_POOL_MEMORY = -1000069000;
constexpr int VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO = 34;
struct VkDescriptorSetAllocateInfo {
    int sType = 0;
    VkDescriptorPool descriptorPool = 0;
    uint32_t descriptorSetCount = 0;
    const uint64_t *pSetLayouts = nullptr;
};
struct ShaderInfo { uint64_t vk_descriptor_set_layouts[1] = {42}; };
struct ShaderID { uintptr_t id; };
struct UniformSetID { VkDescriptorPool pool = 0; VkDescriptorSet set = 0; };
static void require(bool condition, const std::string &message) {
    if (!condition) { throw std::runtime_error(message); }
}
static std::string itos(int value) { return std::to_string(value); }
#define ERR_FAIL_COND_V_MSG(condition, result, message) do { \
    if (condition) { error = (message); return result; } \
} while (false)
#define ERR_FAIL_V_MSG(result, message) do { error = (message); return result; } while (false)
#define DEV_ASSERT(condition) require(static_cast<bool>(condition), "DEV_ASSERT failed: " #condition)
#define WARN_PRINT(message) do { (void)(message); ++warnings; } while (false)

struct Bucket { std::map<VkDescriptorPool, uint32_t> value; };
struct DescriptorSetPools { using Iterator = Bucket *; };
struct MarkedPools {
    std::set<VkDescriptorPool> values;
    void insert(VkDescriptorPool pool) { values.insert(pool); }
    bool has(VkDescriptorPool pool) const { return values.count(pool) != 0; }
    void erase(VkDescriptorPool pool) { values.erase(pool); }
};

struct Fixture {
    Bucket bucket;
    MarkedPools unavailable_descriptor_set_pools;
    std::vector<VkResult> outcomes;
    std::vector<bool> force_calls;
    std::vector<VkDescriptorPool> allocated_pools;
    std::vector<uint32_t> counts_at_allocate;
    std::vector<VkDescriptorPool> destroyed;
    int fail_find_call = -1;
    int unrefs = 0;
    int warnings = 0;
    int expected_linear_index = -1;
    VkDescriptorPool next_pool = 1;
    std::string error;
    // Count models successful allocations since reset for linear pools, not live
    // references. This fixture only rolls back failed attempts, never set-free.
    VkDescriptorPool add_pool(uint32_t count) {
        VkDescriptorPool pool = next_pool++;
        bucket.value[pool] = count;
        return pool;
    }
    VkDescriptorPool _descriptor_set_pool_find_or_create(int, DescriptorSetPools::Iterator *it,
            int index, bool force = false) {
        require(index == expected_linear_index, "find changed linear index");
        force_calls.push_back(force);
        *it = nullptr; // A fresh successful lookup must publish its iterator.
        if (static_cast<int>(force_calls.size()) == fail_find_call) { return 0; }
        *it = &bucket;
        if (!force) {
            for (const auto &entry : bucket.value) {
                if (entry.second < 16 && !unavailable_descriptor_set_pools.has(entry.first)) {
                    return entry.first;
                }
            }
        }
        return add_pool(0);
    }
    void _descriptor_set_pool_unreference(DescriptorSetPools::Iterator it,
            VkDescriptorPool pool, int index) {
        require(index == expected_linear_index, "unreference changed linear index");
        require(it == &bucket, "unreference without valid iterator");
        auto found = bucket.value.find(pool);
        require(found != bucket.value.end() && found->second > 0, "unreference underflow");
        ++unrefs;
        if (--found->second == 0) {
            unavailable_descriptor_set_pools.erase(pool);
            destroyed.push_back(pool);
            bucket.value.erase(found);
        }
    }
    VkResult vkAllocateDescriptorSets(int, const VkDescriptorSetAllocateInfo *info,
            VkDescriptorSet *out) {
        require(info->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, "wrong sType");
        require(info->descriptorSetCount == 1 && info->pSetLayouts && *info->pSetLayouts == 42,
                "wrong allocation layout/count");
        require(info->descriptorPool != 0, "allocated from null pool");
        require(*out == VK_NULL_HANDLE, "descriptor output not reset before attempt");
        auto found = bucket.value.find(info->descriptorPool);
        require(found != bucket.value.end() && found->second > 0, "allocation without reservation");
        const size_t call = allocated_pools.size();
        require(call < outcomes.size(), "unexpected extra allocation attempt");
        allocated_pools.push_back(info->descriptorPool);
        counts_at_allocate.push_back(found->second);
        // A failed call must not leave an output value usable by the retry.
        // Poison it so removing the real block's VK_NULL_HANDLE reset fails.
        *out = outcomes[call] == VK_SUCCESS ? 100 + call : 0xBAD;
        return outcomes[call];
    }
    UniformSetID allocate(int p_linear_pool_index = -1) {
        const int vk_device = 1;
        const int pool_key = 7;
        ShaderInfo shader;
        const ShaderID p_shader{reinterpret_cast<uintptr_t>(&shader)};
        const uint32_t p_set_index = 0;
// @STS2_ALLOCATION_BLOCK@
        require(pool_sets_it == &bucket, "success without final iterator");
        return UniformSetID{vk_pool, vk_descriptor_set};
    }
};

static int cases = 0;
static void success_once() {
    Fixture f;
    const auto pool = f.add_pool(3);
    f.outcomes = {VK_SUCCESS};
    const auto result = f.allocate();
    require(result.pool == pool && result.set != 0, "normal success lost result");
    require(f.bucket.value.at(pool) == 4 && f.unrefs == 0, "normal success count");
    require(f.force_calls == std::vector<bool>{false}, "normal success retried");
    require(f.warnings == 0 && f.error.empty(), "normal success logged error");
    ++cases;
}
static void recover(VkResult failure, int linear_index) {
    Fixture f;
    f.expected_linear_index = linear_index;
    const auto old = f.add_pool(3);
    const auto alternative = f.add_pool(2);
    f.outcomes = {failure, VK_SUCCESS};
    const auto result = f.allocate(linear_index);
    require(result.pool != old && result.pool != alternative && result.set, "retry did not force NEW pool");
    require(f.force_calls == std::vector<bool>({false, true}), "wrong force-new sequence");
    require(f.bucket.value.at(old) == 3 && f.bucket.value.at(alternative) == 2, "old successes lost");
    require(f.bucket.value.at(result.pool) == 1 && f.unrefs == 1, "success reference not exactly once");
    require(f.counts_at_allocate == std::vector<uint32_t>({4, 1}), "wrong temporary counts");
    require(f.unavailable_descriptor_set_pools.has(old) && f.destroyed.empty(), "live old pool destroyed/unmarked");
    require(f.warnings == 1 && f.error.empty(), "recovered allocation returned error");
    ++cases;
}
static void fails_twice() {
    Fixture f;
    const auto old = f.add_pool(3);
    f.outcomes = {VK_ERROR_FRAGMENTED_POOL, VK_ERROR_OUT_OF_POOL_MEMORY};
    const auto result = f.allocate();
    require(!result.set && !result.pool, "double failure returned success");
    require(f.allocated_pools.size() == 2 && f.unrefs == 2 && f.warnings == 1, "double failure not bounded");
    require(f.bucket.value.size() == 1 && f.bucket.value.at(old) == 3, "double failure leaked count");
    require(f.unavailable_descriptor_set_pools.has(old) && f.destroyed.size() == 1, "double failure cleanup");
    require(f.error.find("-1000069000") != std::string::npos, "final allocation error swallowed");
    ++cases;
}
static void fatal_no_retry(VkResult failure) {
    Fixture f;
    const auto old = f.add_pool(3);
    f.outcomes = {failure};
    const auto result = f.allocate();
    require(!result.set && f.force_calls.size() == 1 && f.unrefs == 1 && f.warnings == 0, "fatal error retried");
    require(f.bucket.value.at(old) == 3 && !f.unavailable_descriptor_set_pools.has(old), "fatal cleanup/count");
    require(f.error.find(itos(failure)) != std::string::npos, "fatal error swallowed");
    ++cases;
}
static void create_failure(int attempt) {
    Fixture f;
    f.fail_find_call = attempt;
    if (attempt == 2) { f.add_pool(3); f.outcomes = {VK_ERROR_FRAGMENTED_POOL}; }
    const auto result = f.allocate();
    require(!result.set && !result.pool, "create failure returned success");
    require(f.force_calls.size() == static_cast<size_t>(attempt), "create failure retried");
    require(f.allocated_pools.size() == static_cast<size_t>(attempt - 1) && f.unrefs == attempt - 1,
            "create failure allocated null or unreferenced unreserved pool");
    require(!f.error.empty(), "create failure swallowed");
    if (attempt == 2) { require(f.bucket.value.at(1) == 3, "second create failure lost old count"); }
    ++cases;
}
static void empty_pool_rollback() {
    Fixture f;
    f.outcomes = {VK_ERROR_OUT_OF_POOL_MEMORY, VK_SUCCESS};
    const auto result = f.allocate();
    require(result.pool == 2 && result.set, "empty failed pool retry failed");
    require(f.destroyed == std::vector<VkDescriptorPool>{1} && !f.unavailable_descriptor_set_pools.has(1),
            "empty failed pool not destroyed/unmarked");
    require(f.bucket.value.size() == 1 && f.bucket.value.at(2) == 1 && f.unrefs == 1, "empty rollback leaked");
    ++cases;
}
int main() {
    try {
        success_once();
        for (VkResult failure : {VK_ERROR_FRAGMENTED_POOL, VK_ERROR_OUT_OF_POOL_MEMORY}) {
            recover(failure, -1);
            recover(failure, 0);
        }
        fails_twice();
        for (VkResult failure : {-1, -2, -4}) { fatal_no_retry(failure); }
        create_failure(1);
        create_failure(2);
        empty_pool_rollback();
        std::cout << "PASS: " << cases << " allocation-block cases (stubbed pool helpers; no reset/GPU test).\n";
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "FAIL: " << error.what() << '\n';
        return 1;
    }
}
