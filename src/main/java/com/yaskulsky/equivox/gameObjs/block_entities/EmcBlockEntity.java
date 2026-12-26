package com.yaskulsky.equivox.gameObjs.block_entities;

import java.util.ArrayList;
import java.util.List;
import com.yaskulsky.equivox.api.block_entity.BaseEmcBlockEntity;
import com.yaskulsky.equivox.api.capabilities.PECapabilities;
import com.yaskulsky.equivox.api.capabilities.block_entity.IEmcStorage;
import com.yaskulsky.equivox.gameObjs.registration.impl.BlockEntityTypeRegistryObject;
import com.yaskulsky.equivox.utils.Constants;
import com.yaskulsky.equivox.utils.ItemHelper;
import com.yaskulsky.equivox.utils.MathUtils;
import com.yaskulsky.equivox.utils.WorldHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import com.yaskulsky.equivox.api.inventory.PEItemStacksHandler;
import net.neoforged.neoforge.capabilities.BlockCapabilityCache;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Range;

public abstract class EmcBlockEntity extends BaseEmcBlockEntity {

	private boolean updateComparators;
	//The stored EMC changed since the last updateComparators (only tracked if emcAffectsComparators)
	private boolean emcChangedForComparators;
	//Comparator level of the stored EMC (see emcComparatorLevel) when comparators were last updated or checked, -1 = unknown
	private int lastEmcComparatorLevel = -1;
	private long lastSave;
	//Neighbouring IEmcStorage lookups for sendToAllAcceptors, indexed by Direction#ordinal; created on first use on the server
	@Nullable
	private List<BlockCapabilityCache<IEmcStorage, @Nullable Direction>> acceptorCaches;

	public EmcBlockEntity(BlockEntityTypeRegistryObject<? extends EmcBlockEntity> type, BlockPos pos, BlockState state) {
		this(type, pos, state, Long.MAX_VALUE);
	}

	public EmcBlockEntity(BlockEntityTypeRegistryObject<? extends EmcBlockEntity> type, BlockPos pos, BlockState state,
			@Range(from = 1, to = Long.MAX_VALUE) long maxAmount) {
		super(type.get(), pos, state);
		setMaximumEMC(maxAmount);
	}

	protected void updateComparators(@NotNull Level level, @NotNull BlockPos pos) {
		//Only update the comparator state if we need to update comparators
		//Note: We call this at the end of child implementations to try and update any changes immediately instead
		// of them having to be delayed a tick
		if (emcChangedForComparators) {
			//The stored EMC of collectors and relays changes every tick, mostly without changing the comparator level (a collector
			// even ends most ticks back at 0 after sending), and updating comparators looks up the neighbouring block states and
			// notifies them, so only do it when the level differs from the one comparators were last updated with
			emcChangedForComparators = false;
			int comparatorLevel = emcComparatorLevel();
			if (comparatorLevel < 0 || comparatorLevel != lastEmcComparatorLevel) {
				updateComparators = true;
			}
		}
		if (updateComparators) {
			if (emcAffectsComparators()) {
				lastEmcComparatorLevel = emcComparatorLevel();
			}
			BlockState state = getBlockState();
			if (!state.isAir()) {
				level.updateNeighbourForOutputSignal(pos, state.getBlock());
			}
			updateComparators = false;
		}
	}

	protected boolean emcAffectsComparators() {
		return false;
	}

	/**
	 * The comparator level our block derives from the stored EMC, so that EMC changes only update comparators when they move it.
	 *
	 * @return The level, or -1 if the comparator output does not only depend on the stored and maximum EMC right now, in which
	 * case every EMC change updates comparators.
	 */
	protected int emcComparatorLevel() {
		return MathUtils.scaleToRedstone(getStoredEmc(), getMaximumEmc());
	}

	@Override
	protected void storedEmcChanged() {
		if (level != null) {
			markDirty(level, worldPosition, false);
			if (emcAffectsComparators() && !level.isClientSide()) {
				emcChangedForComparators = true;
			}
		}
	}

	@Override
	public final void setChanged() {
		if (level != null) {
			markDirty(level, worldPosition, true);
		}
	}

	public void markDirty(@NotNull Level level, @NotNull BlockPos pos, boolean recheckComparators) {
		//Copy of the base impl of markDirty in BlockEntity, except only updates comparator state when something changed
		// and if our block supports having a comparator signal, instead of always doing it
		long time = level.getGameTime();
		if (lastSave != time) {
			//Only mark the chunk as dirty at most once per tick
			ChunkAccess chunk = level.getChunk(SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getZ()), ChunkStatus.FULL, false);
			if (chunk != null) {
				chunk.markUnsaved();
			}
			lastSave = time;
		}
		if (recheckComparators && !level.isClientSide()) {
			updateComparators = true;
		}
	}

	/**
	 * The items this block holds, given out once when it is removed. Only real slots belong here, not a view that offers items
	 * somebody still has to pay for.
	 *
	 * @return The handler, or null if there is nothing to give out
	 */
	@Nullable
	protected ResourceHandler<ItemResource> getContentsToDrop() {
		return null;
	}

	@Override
	public void preRemoveSideEffects(@NotNull BlockPos pos, @NotNull BlockState state) {
		super.preRemoveSideEffects(pos, state);
		//The last moment the block entity is still there: Block#onBlockStateChange is called when it is already gone
		if (level != null && !level.isClientSide()) {
			WorldHelper.dropInventory(getContentsToDrop(), level, pos);
		}
	}

	@NotNull
	@Override
	public final CompoundTag getUpdateTag(@NotNull HolderLookup.Provider registries) {
		//TODO: Eventually it would be nice to try and minimize how much data we send in the update tags
		return saveWithoutMetadata(registries);
	}

	@Override
	public final ClientboundBlockEntityDataPacket getUpdatePacket() {
		return ClientboundBlockEntityDataPacket.create(this);
	}

	/**
	 * The amount provided will be divided and evenly distributed as best as possible between adjacent IEmcStorage. This is limited also by our max extract limit
	 *
	 * @param emc The maximum combined emc to send to others
	 *
	 * @return The amount of Emc we actually sent
	 */
	@Range(from = 0, to = Long.MAX_VALUE)
	protected long sendToAllAcceptors(@NotNull Level level, BlockPos pos, long emc) {
		if (emc == 0 || !canProvideEmc()) {
			//If we cannot provide emc then just return
			return 0;
		}
		emc = Math.min(getEmcExtractLimit(), emc);
		long sentEmc = 0;
		List<IEmcStorage> targets = new ArrayList<>();
		for (Direction dir : Constants.DIRECTIONS) {
			IEmcStorage theirEmcStorage = getAcceptor(level, pos, dir);
			if (theirEmcStorage != null) {
				if (!isRelay() || !theirEmcStorage.isRelay()) {
					//If they are both relays don't add the pairing to prevent thrashing
					if (theirEmcStorage.insertEmc(1, EmcAction.SIMULATE) > 0) {
						//If they are wiling to accept any Emc then we consider them to be an "acceptor"
						targets.add(theirEmcStorage);
					}
				}
			}
		}

		if (!targets.isEmpty()) {
			long emcPer = emc / targets.size();
			for (IEmcStorage target : targets) {
				long emcCanProvide = extractEmc(emcPer, EmcAction.SIMULATE);
				long acceptedEmc = target.insertEmc(emcCanProvide, EmcAction.EXECUTE);
				extractEmc(acceptedEmc, EmcAction.EXECUTE);
				sentEmc += acceptedEmc;
			}
		}
		return sentEmc;
	}

	/**
	 * @return The neighbouring IEmcStorage on the given side (cached on the server when pos is our position), or null if there is none
	 */
	@Nullable
	protected IEmcStorage getAcceptor(@NotNull Level level, BlockPos pos, Direction dir) {
		if (level instanceof ServerLevel serverLevel && pos.equals(worldPosition)) {
			if (acceptorCaches == null) {
				acceptorCaches = new ArrayList<>(Constants.DIRECTIONS.length);
				for (Direction side : Direction.values()) {
					acceptorCaches.add(BlockCapabilityCache.create(PECapabilities.EMC_STORAGE_CAPABILITY, serverLevel, pos.relative(side), side.getOpposite()));
				}
			}
			//The cache also returns null while the neighbour's chunk is not loaded
			return acceptorCaches.get(dir.ordinal()).getCapability();
		}
		//Make sure the neighboring block is loaded as if we are on a chunk border on the edge of loaded chunks this may not be the case
		return WorldHelper.getCapability(level, PECapabilities.EMC_STORAGE_CAPABILITY, pos.relative(dir), dir.getOpposite());
	}

	protected class StackHandler extends PEItemStacksHandler {

		protected StackHandler(int size) {
			super(size);
		}

		@Override
		protected void onContentsChanged(int slot) {
			super.onContentsChanged(slot);
			setChanged();
		}
	}

	protected class CompactableStackHandler extends StackHandler {

		//Start as needing to check for compacting when loaded
		private boolean needsCompacting = true;
		private boolean empty;

		protected CompactableStackHandler(int size) {
			super(size);
		}

		@Override
		protected void onContentsChanged(int slot) {
			super.onContentsChanged(slot);
			needsCompacting = true;
		}

		public void compact() {
			if (needsCompacting) {
				if (level != null && !level.isClientSide()) {
					empty = ItemHelper.compactInventory(this);
				}
				needsCompacting = false;
			}
		}

		@Override
		protected void onLoad() {
			super.onLoad();
			empty = true;
			for (int slot = 0, slots = getSlots(); slot < slots; slot++) {
				if (!getStackInSlot(slot).isEmpty()) {
					empty = false;
					break;
				}
			}
		}

		/**
		 * @apiNote Only use this on the server
		 */
		public boolean isEmpty() {
			return empty;
		}
	}
}