#include "drivers/vulkan/sts2_descriptor_pool.h"

#include <cassert>
#include <initializer_list>

int main() {
	for (VkResult error : { VK_ERROR_FRAGMENTED_POOL, VK_ERROR_OUT_OF_POOL_MEMORY }) {
		Sts2DescriptorPool pool{ 2 };
		assert(pool.quarantine_if_exhausted(error));
		assert(!pool.can_allocate(8) && pool.live_sets == 2);
		assert(!pool.release(VK_SUCCESS));
		assert(pool.can_allocate(8) && !pool.can_allocate(1));
		assert(pool.release(VK_SUCCESS));

		// A linear pool cannot regain space from individual set releases.
		Sts2DescriptorPool linear{ 3 };
		assert(linear.quarantine_if_exhausted(error));
		linear.reset(VK_ERROR_UNKNOWN);
		assert(!linear.can_allocate(8) && linear.live_sets == 3);
		linear.reset(VK_SUCCESS);
		assert(linear.can_allocate(1) && linear.live_sets == 0);
	}

	// A failed reset must also exclude an otherwise usable, even empty, pool.
	Sts2DescriptorPool empty;
	empty.reset(VK_ERROR_UNKNOWN);
	assert(!empty.can_allocate(1));
	empty.reset(VK_SUCCESS);
	assert(empty.can_allocate(1));

	// If a free fails, subsequent frees must not expose unaccounted capacity.
	Sts2DescriptorPool draining{ 3 };
	assert(!draining.release(VK_ERROR_UNKNOWN));
	assert(!draining.can_allocate(8));
	assert(!draining.release(VK_SUCCESS));
	assert(!draining.can_allocate(8));
	assert(draining.release(VK_SUCCESS));

	for (VkResult error : { VK_ERROR_OUT_OF_HOST_MEMORY, VK_ERROR_OUT_OF_DEVICE_MEMORY, VK_ERROR_DEVICE_LOST, VK_ERROR_UNKNOWN }) {
		Sts2DescriptorPool pool{ 1 };
		assert(!pool.quarantine_if_exhausted(error));
		assert(pool.can_allocate(2) && pool.live_sets == 1);
	}
}
