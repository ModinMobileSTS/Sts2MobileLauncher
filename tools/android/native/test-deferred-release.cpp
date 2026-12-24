#include "modules/mono/sts2_release_queue.h"

#include <cassert>
#include <memory>
#include <thread>
#include <vector>

using Item = std::unique_ptr<struct Release>;
using Queue = Sts2ReleaseQueue<Item, 128>;

struct Release {
	std::vector<int> &order;
	int id;
	Queue *reenter;

	Release(std::vector<int> &p_order, int p_id, Queue *p_reenter = nullptr) :
			order(p_order), id(p_id), reenter(p_reenter) {}
	~Release() {
		order.push_back(id);
		if (reenter) {
			assert(reenter->push(std::make_unique<Release>(order, 128)));
		}
	}
};

int main() {
	std::vector<int> order;
	Queue queue;
	queue.open();
	std::thread producer([&] {
		for (int i = 0; i < 128; ++i) {
			assert(queue.push(std::make_unique<Release>(order, i, i == 0 ? &queue : nullptr)));
		}
	});
	producer.join();
	assert(order.empty());
	Item overflow = std::make_unique<Release>(order, 129);
	assert(!queue.push(std::move(overflow)) && overflow);
	uint64_t time = 0;
	queue.drain([&] { time += 150; return time; });
	assert((order == std::vector<int>{ 0, 1 }));
	queue.drain([] { return 1; });
	assert(order.size() == 66 && queue.has_work());
	queue.close();
	assert(!queue.has_work() && !queue.push(std::move(overflow)));
	overflow.reset();
	assert(order.size() == 130);
	for (int i = 0; i < 130; ++i) {
		assert(order[i] == i);
	}

	// Shutdown may overlap a producer. Rejected items stay producer-owned;
	// accepted items must have been released by the time close returns.
	std::atomic<int> destroyed{ 0 };
	struct Token {
		std::atomic<int> *count;
		~Token() { ++*count; }
	};
	Sts2ReleaseQueue<std::unique_ptr<Token>, 32> closing;
	closing.open();
	std::thread last([&] {
		for (int i = 0; i < 256; ++i) {
			closing.push(std::unique_ptr<Token>(new Token{ &destroyed }));
		}
	});
	closing.close();
	last.join();
	assert(!closing.has_work() && destroyed == 256);
}
