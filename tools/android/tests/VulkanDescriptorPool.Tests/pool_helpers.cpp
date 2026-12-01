// Host-only fixture. The runner inserts three COMPLETE patched Godot methods.
// Containers below adapt the Godot API shape; they do not implement pool policy.
// Fake Vulkan observes creation/destruction/reset without a driver or GPU.
#include <cstdint>
#include <iostream>
#include <list>
#include <map>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>
#include <iterator>
#include <cstdlib>

static void require(bool ok, const std::string &message) {
    if (!ok) { throw std::runtime_error(message); }
}
static std::string itos(int value) { return std::to_string(value); }
#define DEV_ASSERT(c) require(static_cast<bool>(c), "DEV_ASSERT: " #c)
#define ERR_FAIL_COND_V_MSG(c, r, m) do { if (c) { error = (m); return r; } } while (false)
#define ERR_PRINT(m) do { error = (m); ++errors; } while (false)
#define ALLOCA_ARRAY(T, n) static_cast<T *>(alloca(sizeof(T) * (n)))

template<class K, class V> struct KeyValue { K key; V value; };
template<class K, class V> class ShapeMap {
    using Storage = std::list<KeyValue<K, V>>;
    Storage entries;
public:
    struct Iterator {
        ShapeMap *owner = nullptr;
        typename Storage::iterator pos{};
        explicit operator bool() const { return owner && pos != owner->entries.end(); }
        KeyValue<K, V> *operator->() const { require(static_cast<bool>(*this), "invalid iterator"); return &*pos; }
        KeyValue<K, V> &operator*() const { return *operator->(); }
        Iterator &operator++() { ++pos; return *this; }
        bool operator==(const Iterator &other) const {
            return owner == other.owner && (!owner || pos == other.pos);
        }
        bool operator!=(const Iterator &other) const { return !(*this == other); }
    };
    Iterator begin() { return {this, entries.begin()}; }
    Iterator end() { return {this, entries.end()}; }
    Iterator find(const K &key) {
        for (auto it = begin(); it != end(); ++it) { if (it->key == key) { return it; } }
        return end();
    }
    Iterator insert(const K &key, const V &value) {
        auto it = find(key);
        if (it) { it->value = value; return it; }
        entries.push_back({key, value});
        return {this, std::prev(entries.end())};
    }
    V &operator[](const K &key) { auto it = find(key); return (it ? it : insert(key, V{}))->value; }
    void erase(const K &key) { auto it = find(key); if (it) { remove(it); } }
    void remove(Iterator it) { require(it.owner == this && static_cast<bool>(it), "wrong map removal"); entries.erase(it.pos); }
    bool is_empty() const { return entries.empty(); }
};
template<class K, class V> using HashMap = ShapeMap<K, V>;
using VkDescriptorPool = uint64_t;
using VkResult = int32_t;
constexpr VkDescriptorPool VK_NULL_HANDLE = 0;
constexpr VkResult VK_SUCCESS = 0;
constexpr int VK_OBJECT_TYPE_DESCRIPTOR_POOL = 1;
constexpr int VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO = 33;
constexpr int VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT = 1;
enum {
    UNIFORM_TYPE_SAMPLER, UNIFORM_TYPE_SAMPLER_WITH_TEXTURE, UNIFORM_TYPE_TEXTURE,
    UNIFORM_TYPE_IMAGE, UNIFORM_TYPE_TEXTURE_BUFFER, UNIFORM_TYPE_SAMPLER_WITH_TEXTURE_BUFFER,
    UNIFORM_TYPE_IMAGE_BUFFER, UNIFORM_TYPE_UNIFORM_BUFFER, UNIFORM_TYPE_STORAGE_BUFFER,
    UNIFORM_TYPE_INPUT_ATTACHMENT, UNIFORM_TYPE_MAX
};
enum {
    VK_DESCRIPTOR_TYPE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
    VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
    VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER,
    VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
    VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT
};
struct VkDescriptorPoolSize { int type = 0; uint32_t descriptorCount = 0; };
struct VkDescriptorPoolCreateInfo {
    int sType = 0; uint32_t flags = 0, maxSets = 0, poolSizeCount = 0;
    const VkDescriptorPoolSize *pPoolSizes = nullptr;
};
struct DescriptorSetPoolKey {
    int identity = 0;
    uint32_t uniform_type[UNIFORM_TYPE_MAX] = {1};
    bool operator==(const DescriptorSetPoolKey &other) const { return identity == other.identity; }
};
struct MarkedPools {
    std::set<VkDescriptorPool> values;
    bool has(VkDescriptorPool pool) const { return values.count(pool) != 0; }
    void insert(VkDescriptorPool pool) { values.insert(pool); }
    void erase(VkDescriptorPool pool) { values.erase(pool); }
};
namespace VKC { static const void *get_allocation_callbacks(int) { return nullptr; } }
struct RenderingDeviceDriverVulkan {
    using DescriptorSetPools = ShapeMap<DescriptorSetPoolKey, HashMap<VkDescriptorPool, uint32_t>>;
    DescriptorSetPools descriptor_set_pools;
    HashMap<int, DescriptorSetPools> linear_descriptor_set_pools;
    MarkedPools unavailable_descriptor_set_pools;
    bool linear_descriptor_pools_enabled = true;
    uint32_t max_descriptor_sets_per_pool = 16;
    int vk_device = 1;
    VkDescriptorPool next_pool = 1;
    VkResult create_result = VK_SUCCESS;
    std::map<VkDescriptorPool, VkResult> reset_results;
    std::vector<VkDescriptorPool> destroyed, reset_calls;
    std::vector<uint32_t> create_flags;
    std::string error;
    int errors = 0;
    VkResult vkCreateDescriptorPool(int, const VkDescriptorPoolCreateInfo *info, const void *, VkDescriptorPool *pool) {
        require(info->sType == VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO && info->maxSets == 16, "bad create info");
        require(info->poolSizeCount == 1 && info->pPoolSizes[0].descriptorCount == 16, "bad pool sizes");
        create_flags.push_back(info->flags);
        if (create_result != VK_SUCCESS) { return create_result; }
        *pool = next_pool++;
        return VK_SUCCESS;
    }
    void vkDestroyDescriptorPool(int, VkDescriptorPool pool, const void *) { destroyed.push_back(pool); }
    VkResult vkResetDescriptorPool(int, VkDescriptorPool pool, int flags) {
        require(flags == 0, "bad reset flags"); reset_calls.push_back(pool); return reset_results[pool];
    }
    VkDescriptorPool _descriptor_set_pool_find_or_create(const DescriptorSetPoolKey &, DescriptorSetPools::Iterator *, int, bool = false);
    void _descriptor_set_pool_unreference(DescriptorSetPools::Iterator, VkDescriptorPool, int);
    void linear_uniform_set_pools_reset(int);
};
// @STS2_POOL_METHODS@

using Driver = RenderingDeviceDriverVulkan;
using PoolIterator = Driver::DescriptorSetPools::Iterator;
static int cases = 0;
static VkDescriptorPool create(Driver &d, PoolIterator &it, int index = -1, int key = 0, bool force = false) {
    DescriptorSetPoolKey k; k.identity = key;
    const auto pool = d._descriptor_set_pool_find_or_create(k, &it, index, force);
    require(pool && static_cast<bool>(it), "create did not publish valid iterator"); return pool;
}
static void find_policy(int index) {
    Driver d; PoolIterator it;
    const auto old = create(d, it, index); it->value[old] = 3;
    d.unavailable_descriptor_set_pools.insert(old);
    const auto usable = create(d, it, index); it->value[usable] = 2;
    require(usable != old && it->value[old] == 3, "quarantined pool reused");
    require(create(d, it, index) == usable, "usable pool not reused");
    const auto fresh = create(d, it, index, 0, true);
    require(fresh != old && fresh != usable && it->value[fresh] == 0, "force-new reused pool");
    require(d.create_flags == std::vector<uint32_t>(3, index < 0 ? 1 : 0), "incorrect ordinary/linear flags");
    ++cases;
}
static void capacity_policy() {
    Driver d; PoolIterator it;
    const auto full = create(d, it); it->value[full] = 16;
    require(create(d, it) != full && it->value[full] == 16, "full pool reused"); ++cases;
}
static void release_policy(int index) {
    Driver d; PoolIterator it;
    const auto pool = create(d, it, index); it->value[pool] = 2;
    d.unavailable_descriptor_set_pools.insert(pool);
    d._descriptor_set_pool_unreference(it, pool, index);
    require(it->value[pool] == 1 && d.destroyed.empty() && d.unavailable_descriptor_set_pools.has(pool), "live pool destroyed/unmarked");
    d._descriptor_set_pool_unreference(it, pool, index);
    require(d.destroyed == std::vector<VkDescriptorPool>{pool} && !d.unavailable_descriptor_set_pools.has(pool), "final release not destroyed/unmarked");
    auto &map = index < 0 ? d.descriptor_set_pools : d.linear_descriptor_set_pools[index];
    require(map.is_empty(), "empty bucket retained");
    const auto replacement = create(d, it, index);
    require(replacement != pool, "lookup after erased bucket not fresh"); ++cases;
}
static void release_keeps_sibling() {
    Driver d; PoolIterator it;
    const auto old = create(d, it); it->value[old] = 1;
    const auto sibling = create(d, it, -1, 0, true); it->value[sibling] = 4;
    d.unavailable_descriptor_set_pools.insert(old);
    d._descriptor_set_pool_unreference(it, old, -1);
    require(!it->value.find(old) && it->value[sibling] == 4, "release removed sibling/bucket"); ++cases;
}
static void create_failure() {
    Driver d; PoolIterator it;
    d.create_result = -2;
    DescriptorSetPoolKey key;
    require(d._descriptor_set_pool_find_or_create(key, &it, -1) == 0 && !it, "failed creation published pool");
    require(d.descriptor_set_pools.is_empty() && !d.error.empty(), "failed creation leaked bucket/swallowed error"); ++cases;
}
static void reset_policy() {
    Driver d; PoolIterator a, b, c, other, ordinary;
    const auto success = create(d, a, 0); a->value[success] = 5;
    const auto failure = create(d, b, 0, 0, true); b->value[failure] = 7;
    const auto other_key = create(d, c, 0, 1); c->value[other_key] = 9;
    const auto untouched = create(d, other, 1); other->value[untouched] = 11;
    const auto normal = create(d, ordinary); ordinary->value[normal] = 3;
    for (auto pool : {success, failure, other_key, untouched, normal}) { d.unavailable_descriptor_set_pools.insert(pool); }
    d.reset_results[failure] = -4;
    d.linear_uniform_set_pools_reset(0);
    require(a->value[success] == 0 && c->value[other_key] == 0, "successful reset kept counts");
    require(!d.unavailable_descriptor_set_pools.has(success) && !d.unavailable_descriptor_set_pools.has(other_key), "successful reset kept quarantine");
    require(b->value[failure] == 7 && d.unavailable_descriptor_set_pools.has(failure) && d.errors == 1, "failed reset lost count/quarantine/error");
    require(other->value[untouched] == 11 && d.unavailable_descriptor_set_pools.has(untouched), "other linear index changed");
    require(ordinary->value[normal] == 3 && d.unavailable_descriptor_set_pools.has(normal), "ordinary pool changed");
    require(d.reset_calls == std::vector<VkDescriptorPool>({success, failure, other_key}), "wrong reset coverage");
    require(create(d, a, 0) == success, "successful reset pool not reusable");
    d.reset_results[failure] = VK_SUCCESS;
    d.linear_uniform_set_pools_reset(0);
    require(b->value[failure] == 0 && !d.unavailable_descriptor_set_pools.has(failure), "later successful reset did not recover");
    ++cases;
}
static void failed_reset_marks_unmarked() {
    Driver d; PoolIterator it;
    const auto pool = create(d, it, 2); it->value[pool] = 4;
    d.reset_results[pool] = -2; d.linear_uniform_set_pools_reset(2);
    require(it->value[pool] == 4 && d.unavailable_descriptor_set_pools.has(pool), "failed reset did not quarantine");
    require(create(d, it, 2) != pool, "failed-reset pool reused"); ++cases;
}
static void disabled_reset() {
    Driver d; PoolIterator it;
    const auto pool = create(d, it, 0); it->value[pool] = 6;
    d.unavailable_descriptor_set_pools.insert(pool); d.linear_descriptor_pools_enabled = false;
    d.linear_uniform_set_pools_reset(0);
    require(d.reset_calls.empty() && it->value[pool] == 6 && d.unavailable_descriptor_set_pools.has(pool), "disabled reset touched pool"); ++cases;
}
int main() {
    try {
        find_policy(-1); find_policy(0); capacity_policy(); release_policy(-1); release_policy(0);
        release_keeps_sibling(); create_failure(); reset_policy(); failed_reset_marks_unmarked(); disabled_reset();
        std::cout << "PASS: " << cases << " extracted pool-helper/reset cases (container adapters/fake Vulkan; no GPU).\n";
        return 0;
    } catch (const std::exception &error) { std::cerr << "FAIL: " << error.what() << '\n'; return 1; }
}
